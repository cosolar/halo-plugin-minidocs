/**
 * 阅读页渲染入口（主线程）。
 *
 * 流程：raw → IndexedDB 缓存 → Worker 渲染 → 插入 DOM → mermaid 按需增强。
 * 通过 window.MDReader 暴露给 doc-page.js 使用。
 */
import { RENDER_VERSION } from "./md";

const DB_NAME = "minidocs-reader";
const DB_STORE = "renders";
/** 单条 HTML 超过该长度不写缓存，避免占满浏览器存储 */
const MAX_CACHE_CHARS = 2_000_000;

let dbPromise: Promise<IDBDatabase | null> | null = null;

function openDb(): Promise<IDBDatabase | null> {
  if (!dbPromise) {
    dbPromise = new Promise((resolve) => {
      try {
        const req = indexedDB.open(DB_NAME, 1);
        req.onupgradeneeded = () => {
          const db = req.result;
          if (!db.objectStoreNames.contains(DB_STORE)) {
            db.createObjectStore(DB_STORE);
          }
        };
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => resolve(null);
      } catch {
        resolve(null);
      }
    });
  }
  return dbPromise;
}

async function cacheGet(key: string): Promise<string | null> {
  const db = await openDb();
  if (!db) {
    return null;
  }
  return new Promise((resolve) => {
    try {
      const req = db.transaction(DB_STORE, "readonly").objectStore(DB_STORE).get(key);
      req.onsuccess = () => resolve(typeof req.result === "string" ? req.result : null);
      req.onerror = () => resolve(null);
    } catch {
      resolve(null);
    }
  });
}

async function cachePut(key: string, html: string): Promise<void> {
  if (html.length > MAX_CACHE_CHARS) {
    return;
  }
  const db = await openDb();
  if (!db) {
    return;
  }
  try {
    db.transaction(DB_STORE, "readwrite").objectStore(DB_STORE).put(html, key);
  } catch {
    /* 缓存失败不影响渲染 */
  }
}

/** FNV-1a 32 位哈希，仅用于缓存 key */
function hash(str: string): string {
  let h = 0x811c9dc5;
  for (let i = 0; i < str.length; i++) {
    h ^= str.charCodeAt(i);
    h = Math.imul(h, 0x01000193);
  }
  return (h >>> 0).toString(36) + "-" + str.length.toString(36);
}

let worker: Worker | null = null;
let seq = 0;
const pending = new Map<number, { resolve: (v: string) => void; reject: (e: any) => void }>();

function ensureWorker(): Worker {
  if (!worker) {
    worker = new Worker(new URL("./render.worker.ts", import.meta.url), {
      type: "module",
    });
    worker.onmessage = (event: MessageEvent) => {
      const { id, html, error } = event.data || {};
      const task = pending.get(id);
      if (!task) {
        return;
      }
      pending.delete(id);
      if (error) {
        task.reject(new Error(error));
      } else {
        task.resolve(html || "");
      }
    };
    worker.onerror = (e) => {
      pending.forEach((task) => task.reject(e));
      pending.clear();
      worker = null;
    };
  }
  return worker;
}

/** 站点是否已启用 Shiki 代码高亮插件（@halo-dev/shiki-code-element 注册的 Web Component） */
function currentHighlightMode(): "prism" | "none" {
  try {
    if (typeof customElements !== "undefined" && customElements.get("shiki-code")) {
      return "none";
    }
  } catch {
    /* 旧浏览器忽略 */
  }
  return "prism";
}

function renderViaWorker(raw: string, highlight: "prism" | "none"): Promise<string> {
  const id = ++seq;
  const w = ensureWorker();
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject });
    w.postMessage({ id, raw, highlight });
  });
}

/**
 * Markdown → HTML（优先读取缓存）。
 */
export async function renderToHtml(raw: string): Promise<string> {
  if (!raw || !raw.trim()) {
    return "";
  }
  const highlight = currentHighlightMode();
  const key = `${RENDER_VERSION}:${highlight}:${hash(raw)}`;
  const cached = await cacheGet(key);
  if (cached != null) {
    return cached;
  }
  const html = await renderViaWorker(raw, highlight);
  cachePut(key, html);
  return html;
}

let mermaidApi: any = null;

async function getMermaid(): Promise<any> {
  if (!mermaidApi) {
    const mod = await import("mermaid");
    mermaidApi = (mod as any).default ?? mod;
    mermaidApi.initialize({ startOnLoad: false, securityLevel: "loose" });
  }
  return mermaidApi;
}

function escapeHtml(str: string): string {
  return str
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

/* ================= 正文图片 / 图表灯箱（画布整体缩放、拖拽移动） ================= */
let lbEl: HTMLDivElement | null = null;
let lbViewport: HTMLDivElement | null = null;
let lbCanvas: HTMLDivElement | null = null;
let lbToolbar: HTMLDivElement | null = null;
let lbStage: HTMLDivElement | null = null;
let lbLabel: HTMLSpanElement | null = null;
let lbNode: HTMLElement | null = null;
let lbBaseW = 1;
let lbBaseH = 1;
let lbScale = 1;
let lbTx = 0;
let lbTy = 0;
let lbFit = 1;
let lbDragging = false;
let lbMoved = false;
let lbStartX = 0;
let lbStartY = 0;
let lbOriginTx = 0;
let lbOriginTy = 0;

/** 画布内边距（缩放时同比例放大，背景与图形一起缩放） */
const LB_PAD = 40;
const LB_MIN = 0.1;
const LB_MAX = 8;

function lbApply(): void {
  if (!lbCanvas || !lbStage || !lbNode) {
    return;
  }
  const w = Math.max(1, Math.round(lbBaseW * lbScale));
  const h = Math.max(1, Math.round(lbBaseH * lbScale));
  const pad = Math.round(LB_PAD * lbScale);
  lbCanvas.style.width = `${w + pad * 2}px`;
  lbCanvas.style.height = `${h + pad * 2}px`;
  lbCanvas.style.padding = `${pad}px`;
  // 直接改宽高：SVG 走矢量重绘，位图按新尺寸渲染，二者都随白色画布一起缩放
  lbNode.style.width = `${w}px`;
  lbNode.style.height = `${h}px`;
  // 平移作用在整块白色画布上，保证画布与图形是一个整体
  lbCanvas.style.transform = `translate3d(${lbTx}px, ${lbTy}px, 0)`;
  if (lbLabel) {
    lbLabel.textContent = `${Math.round(lbScale * 100)}%`;
  }
}

function lbZoom(factor: number): void {
  const next = Math.min(LB_MAX, Math.max(LB_MIN, lbScale * factor));
  lbScale = Math.round(next * 1000) / 1000;
  lbApply();
}

function closeLightbox(): void {
  if (!lbEl) {
    return;
  }
  lbEl.classList.remove("open");
  document.body.style.overflow = "";
  if (lbStage) {
    lbStage.innerHTML = "";
  }
  if (lbCanvas) {
    lbCanvas.style.transform = "";
  }
  lbNode = null;
}

function ensureLightbox(): HTMLDivElement {
  if (lbEl) {
    return lbEl;
  }
  lbEl = document.createElement("div");
  lbEl.className = "md-lightbox";
  lbEl.innerHTML =
    '<div class="md-lb-toolbar">' +
    '<button type="button" class="md-lb-btn" data-lb="in" title="放大">＋</button>' +
    '<span class="md-lb-scale">100%</span>' +
    '<button type="button" class="md-lb-btn" data-lb="out" title="缩小">−</button>' +
    '<button type="button" class="md-lb-btn" data-lb="reset" title="重置">↺</button>' +
    '<button type="button" class="md-lb-btn md-lb-close" data-lb="close" title="关闭（Esc）">✕</button>' +
    "</div>" +
    '<div class="md-lb-viewport"><div class="md-lb-canvas"><div class="md-lb-stage"></div></div></div>' +
    '<div class="md-lb-hint">滚轮 / 双击缩放 · 拖动平移 · 双击复位 · 点击图形外关闭</div>';
  document.body.appendChild(lbEl);

  lbViewport = lbEl.querySelector<HTMLDivElement>(".md-lb-viewport");
  lbCanvas = lbEl.querySelector<HTMLDivElement>(".md-lb-canvas");
  lbToolbar = lbEl.querySelector<HTMLDivElement>(".md-lb-toolbar");
  lbStage = lbEl.querySelector<HTMLDivElement>(".md-lb-stage");
  lbLabel = lbEl.querySelector<HTMLSpanElement>(".md-lb-scale");

  lbEl.addEventListener("click", (e) => {
    const target = e.target as HTMLElement;
    const act = target.closest<HTMLElement>("[data-lb]")?.dataset.lb;
    if (act === "close") {
      closeLightbox();
    } else if (act === "in") {
      lbZoom(1.25);
    } else if (act === "out") {
      lbZoom(1 / 1.25);
    } else if (act === "reset") {
      lbScale = lbFit;
      lbTx = 0;
      lbTy = 0;
      lbApply();
    } else {
      // 用点击坐标判断是否落在图形/工具栏内：不依赖 event.target，
      // 避免浏览器指针捕获把 target 改成视口导致“点哪都关闭”
      if (!lbMoved && lbToolbar) {
        const x = e.clientX;
        const y = e.clientY;
        const inRect = (r: DOMRect) => x >= r.left && x <= r.right && y >= r.top && y <= r.bottom;
        const imageRect = (lbNode || lbCanvas)?.getBoundingClientRect();
        const inImage = !!imageRect && inRect(imageRect);
        if (!inImage && !inRect(lbToolbar.getBoundingClientRect())) {
          closeLightbox();
        }
      }
      lbMoved = false;
    }
  });

  if (lbViewport) {
    lbViewport.addEventListener("wheel", (e) => {
      e.preventDefault();
      lbZoom(e.deltaY < 0 ? 1.12 : 1 / 1.12);
    }, { passive: false });

    // 双击：未放大时放大到 2 倍适配尺寸，已放大则复位
    lbViewport.addEventListener("dblclick", (e) => {
      e.preventDefault();
      if (lbScale > lbFit * 1.02) {
        lbScale = lbFit;
        lbTx = 0;
        lbTy = 0;
      } else {
        lbScale = Math.min(LB_MAX, lbFit * 2);
      }
      lbApply();
    });

    lbViewport.addEventListener("pointerdown", (e) => {
      if (e.button !== 0) {
        return;
      }
      lbDragging = true;
      lbMoved = false;
      lbStartX = e.clientX;
      lbStartY = e.clientY;
      lbOriginTx = lbTx;
      lbOriginTy = lbTy;
      lbViewport!.classList.add("is-grabbing");
      lbViewport!.setPointerCapture(e.pointerId);
    });

    lbViewport.addEventListener("pointermove", (e) => {
      if (!lbDragging) {
        return;
      }
      lbTx = lbOriginTx + (e.clientX - lbStartX);
      lbTy = lbOriginTy + (e.clientY - lbStartY);
      if (Math.abs(e.clientX - lbStartX) > 4 || Math.abs(e.clientY - lbStartY) > 4) {
        lbMoved = true;
      }
      lbApply();
    });

    const endDrag = (e: PointerEvent) => {
      if (!lbDragging) {
        return;
      }
      lbDragging = false;
      lbViewport?.classList.remove("is-grabbing");
      try {
        lbViewport?.releasePointerCapture(e.pointerId);
      } catch {
        /* 忽略 */
      }
    };
    lbViewport.addEventListener("pointerup", endDrag);
    lbViewport.addEventListener("pointercancel", endDrag);
  }

  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape" && lbEl?.classList.contains("open")) {
      closeLightbox();
    }
  });

  return lbEl;
}

/** 打开灯箱：img / SVG 都放进白色画布，缩放时画布与内容一起放大 */
function openLightbox(source: HTMLElement): void {
  ensureLightbox();
  if (!lbStage || !lbEl) {
    return;
  }
  const rect = source.getBoundingClientRect();
  lbStage.innerHTML = "";
  const baseW = Math.max(120, rect.width);
  const baseH = Math.max(80, rect.height);
  if (source.tagName === "IMG") {
    const img = document.createElement("img");
    const src = (source as HTMLImageElement).currentSrc || (source as HTMLImageElement).src;
    img.src = src;
    img.alt = (source as HTMLImageElement).alt || "";
    lbNode = img;
    lbStage.appendChild(img);
  } else {
    const clone = source.cloneNode(true) as SVGElement;
    clone.style.maxWidth = "none";
    clone.style.cursor = "inherit";
    lbNode = clone as unknown as HTMLElement;
    lbStage.appendChild(clone);
  }
  lbBaseW = baseW;
  lbBaseH = baseH;
  const area = lbViewport?.getBoundingClientRect();
  const maxW = Math.max(160, (area?.width || window.innerWidth) - 64);
  const maxH = Math.max(120, (area?.height || window.innerHeight) - 64);
  lbFit = Math.min(1, maxW / (baseW + LB_PAD * 2), maxH / (baseH + LB_PAD * 2));
  lbScale = lbFit;
  lbTx = 0;
  lbTy = 0;
  lbApply();
  lbEl.classList.add("open");
  document.body.style.overflow = "hidden";
}

/** 事件委托：mermaid 代码/图片切换、图片与图表点击放大 */
function enhanceContent(root: HTMLElement): void {
  if (root.dataset.mdEnhance === "1") {
    return;
  }
  root.dataset.mdEnhance = "1";
  root.addEventListener("click", (e) => {
    const target = e.target as HTMLElement | null;
    if (!target || !target.closest) {
      return;
    }
    const tab = target.closest<HTMLElement>("[data-md-mermaid-tab]");
    if (tab) {
      const block = tab.closest<HTMLElement>(".md-mermaid");
      if (block) {
        const mode = tab.dataset.mdMermaidTab || "img";
        block.classList.toggle("show-code", mode === "code");
        block.querySelectorAll<HTMLElement>("[data-md-mermaid-tab]").forEach((item) => {
          item.classList.toggle("is-active", item.dataset.mdMermaidTab === mode);
        });
      }
      return;
    }
    if (target.tagName === "IMG") {
      openLightbox(target);
      return;
    }
    const svg = target.closest(".md-mermaid svg") as SVGElement | null;
    if (svg) {
      openLightbox(svg as unknown as HTMLElement);
    }
  });
}

/**
 * mermaid 必须主线程 + 真实布局才能测量尺寸，因此只渲染进入视口的图表。
 */
function enhanceMermaid(root: HTMLElement): void {
  const nodes = Array.from(root.querySelectorAll<HTMLElement>(".md-mermaid"));
  if (!nodes.length) {
    return;
  }
  const renderNode = async (el: HTMLElement) => {
    if (el.dataset.mdRendered === "1" || el.dataset.mdRendering === "1") {
      return;
    }
    el.dataset.mdRendering = "1";
    try {
      const mermaid = await getMermaid();
      const src = decodeURIComponent(el.dataset.mermaid || "");
      const id = `md-mermaid-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
      const { svg } = await mermaid.render(id, src);
      el.innerHTML =
        '<div class="md-mermaid-bar">' +
        '<div class="md-mermaid-seg">' +
        '<button type="button" class="md-mermaid-seg-item is-active" data-md-mermaid-tab="img">图片</button>' +
        '<button type="button" class="md-mermaid-seg-item" data-md-mermaid-tab="code">代码</button>' +
        "</div>" +
        "</div>" +
        `<div class="md-mermaid-canvas">${svg}</div>` +
        `<div class="md-mermaid-src"><div class="md-mermaid-code">${escapeHtml(src)}</div></div>`;
      el.dataset.mdRendered = "1";
    } catch (e) {
      el.classList.add("md-mermaid-error");
      console.warn("mermaid 渲染失败", e);
    } finally {
      delete el.dataset.mdRendering;
    }
  };
  if (typeof IntersectionObserver === "undefined") {
    nodes.forEach(renderNode);
    return;
  }
  const io = new IntersectionObserver(
    (entries) => {
      entries.forEach((entry) => {
        if (!entry.isIntersecting) {
          return;
        }
        io.unobserve(entry.target);
        void renderNode(entry.target as HTMLElement);
      });
    },
    { rootMargin: "240px 0px" }
  );
  nodes.forEach((node) => io.observe(node));
}

/**
 * 把 Markdown 渲染进指定容器。
 */
export async function mount(el: HTMLElement, raw: string): Promise<void> {
  const html = await renderToHtml(raw);
  el.innerHTML = html;
  el.dataset.mdRender = "done";
  enhanceContent(el);
  // 站点装了 Shiki 时，代码块样式交给插件，阅读页样式需让位（见 doc-page.css）
  if (currentHighlightMode() === "none") {
    el.classList.add("md-shiki-enabled");
  }
  enhanceMermaid(el);
}

(window as any).MDReader = { mount, renderToHtml };

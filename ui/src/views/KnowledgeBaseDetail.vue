<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from "vue";
import { onBeforeRouteLeave, useRoute, useRouter } from "vue-router";
import {
  Dialog,
  Toast,
  VButton,
  VEmpty,
  VLoading,
  VModal,
  VSpace,
  IconArrowLeft,
  IconArrowUpLine,
  IconAddCircle,
  IconFolder,
  IconPages,
  IconArrowRight,
  IconArrowDown,
  IconRiPencilFill,
  IconSave,
  IconSendPlaneFill,
  IconRefreshLine,
  IconDeleteBin,
  IconClipboardLine,
  IconSettings,
  IconSearch,
  IconClose,
  IconInformation,
  IconList,
  IconCheckboxCircle,
  IconEye,
  IconUpload,
} from "@halo-dev/components";
import { axiosInstance, consoleApiClient } from "@halo-dev/api-client";
import { utils } from "@halo-dev/ui-shared";
// ByteMD 编辑器体积较大，按需懒加载
const MarkdownEditor = defineAsyncComponent(
  () => import("../components/MarkdownEditor.vue")
);
import { htmlToMarkdown } from "../utils/markdown";

interface KnowledgeBase {
  metadata: { name: string; creationTimestamp?: string };
  spec: {
    displayName: string;
    description?: string;
    publicVisible?: boolean;
    creatorName?: string;
    creationTime?: string;
    cover?: string;
    updateTime?: string;
    [key: string]: unknown;
  };
}

interface DocTreeNode {
  name: string;
  title: string;
  slug?: string;
  phase?: string;
  publishTime?: string;
  priority?: number;
  parentName?: string;
  children?: DocTreeNode[];
}

interface KnowledgeBaseDoc {
  metadata: { name: string; creationTimestamp?: string };
  spec: {
    knowledgeBaseName: string;
    title: string;
    slug?: string;
    author?: string;
    creationTime?: string;
    cover?: string;
    summary?: string;
    updateTime?: string;
    raw?: string;
    parentName?: string;
    priority?: number;
    tags?: string[];
    phase?: string;
    publishTime?: string;
  };
}

interface FlattenedNode {
  node: DocTreeNode;
  depth: number;
}

const API_PREFIX = "/apis/console.api.minidocs.halo.run/v1alpha1";

const route = useRoute();
const router = useRouter();
const kbName = route.params.name as string;

const kb = ref<KnowledgeBase | null>(null);
const tree = ref<DocTreeNode[]>([]);
const treeLoading = ref(false);
const selected = ref<DocTreeNode | null>(null);
const doc = ref<KnowledgeBaseDoc | null>(null);
const docLoading = ref(false);
const saving = ref(false);

const docForm = reactive({
  title: "",
  raw: "",
  markdown: "",
  slug: "",
  priority: "",
  author: "",
  cover: "",
  summary: "",
  phase: "draft",
});
const moveParent = ref("");
const moveModalVisible = ref(false);
const createModalVisible = ref(false);
const createTitle = ref("");
const parentTarget = ref<DocTreeNode | null>(null);

// 文档封面上传
const docCoverInput = ref<HTMLInputElement | null>(null);

// 批量导入 Markdown
const importModalVisible = ref(false);
const importParent = ref("");
const importFiles = ref<File[]>([]);
const importFileInput = ref<HTMLInputElement | null>(null);
const importing = ref(false);
// 字数惰性计算，避免每字符输入都对大字符串 replace 一次
const wordCount = computed(() =>
  docForm.markdown ? docForm.markdown.replace(/\s/g, "").length : 0
);

// 别名（slug）冲突检测：同一知识库内其他文档已使用该 slug 时返回冲突文档标题
const slugConflict = computed(() => {
  const slug = docForm.slug.trim();
  if (!slug || !selected.value || slug === (doc.value?.spec.slug || "")) {
    return "";
  }
  let conflict = "";
  const walk = (nodes: DocTreeNode[]) => {
    for (const node of nodes) {
      if (conflict) {
        return;
      }
      if (node.name !== selected.value?.name && node.slug === slug) {
        conflict = node.title;
        return;
      }
      if (node.children?.length) {
        walk(node.children);
      }
    }
  };
  walk(tree.value);
  return conflict;
});

// Markdown 编辑器引用（懒加载组件）
const markdownEditorRef = ref<{
  getContent: () => string;
  getHtml: () => string;
  setContent: (c: string) => void;
  scrollToTop: () => void;
  switchToPreview: () => void;
  switchToEdit: () => void;
} | null>(null);

const expanded = ref<Set<string>>(new Set());
const allExpanded = ref(false);

// localStorage 布局状态 key（按知识库区分）
const layoutStorageKey = () => `minidocs:kb-layout:${kbName}`;
function restoreLayout() {
  try {
    const raw = localStorage.getItem(layoutStorageKey());
    if (!raw) return;
    const data = JSON.parse(raw);
    if (data.expanded && Array.isArray(data.expanded)) {
      expanded.value = new Set(data.expanded);
    }
    if (typeof data.sidebarWidth === "number") {
      sidebarWidth.value = Math.min(600, Math.max(220, data.sidebarWidth));
    }
    if (typeof data.tocWidth === "number") {
      tocWidth.value = Math.min(TOC_MAX_WIDTH, Math.max(TOC_MIN_WIDTH, data.tocWidth));
    }
  } catch { /* ignore */ }
}
function persistLayout() {
  try {
    localStorage.setItem(layoutStorageKey(), JSON.stringify({
      expanded: Array.from(expanded.value),
      sidebarWidth: sidebarWidth.value,
      tocWidth: tocWidth.value,
    }));
  } catch { /* ignore */ }
}

// ===== 未保存内容提醒 + 本地草稿自动保存/恢复 =====
const dirty = ref(false);
const DRAFT_PREFIX = `minidocs:doc-draft:${kbName}:`;
const draftKey = (docName: string) => `${DRAFT_PREFIX}${docName}`;

interface DraftData {
  markdown: string;
  title: string;
  updatedAt: number;
}

// 是否“有未保存改动”：正文或标题发生了变更
function computeDirty() {
  const md = docForm.markdown.trim();
  const savedRaw = (doc.value?.spec.raw || "").trim();
  if (md !== savedRaw) return true;
  if (docForm.title !== (doc.value?.spec.title || "")) return true;
  return false;
}

function saveDraftNow() {
  if (!selected.value || !dirty.value) return;
  const draft: DraftData = {
    markdown: docForm.markdown,
    title: docForm.title,
    updatedAt: Date.now(),
  };
  try {
    localStorage.setItem(draftKey(selected.value.name), JSON.stringify(draft));
  } catch { /* ignore */ }
}

function clearDraft(docName?: string) {
  if (!docName && selected.value) docName = selected.value.name;
  if (!docName) return;
  try {
    localStorage.removeItem(draftKey(docName));
  } catch { /* ignore */ }
}

// 返回本地是否有该文档的未保存草稿
function getLocalDraft(docName: string): DraftData | null {
  try {
    const raw = localStorage.getItem(draftKey(docName));
    if (!raw) return null;
    return JSON.parse(raw) as DraftData;
  } catch {
    return null;
  }
}

// 离开守卫：有未保存改动时挂起导航，弹确认框
let pendingLeave: ((abort?: boolean) => void) | null = null;
const leaveModalVisible = ref(false);
onBeforeRouteLeave((_to, _from, next) => {
  if (!dirty.value) {
    next();
    return;
  }
  saveDraftNow();
  pendingLeave = next;
  leaveModalVisible.value = true;
});
function confirmLeave() {
  const nav = pendingNav;
  const leave = pendingLeave;
  pendingNav = null;
  pendingLeave = null;
  leaveModalVisible.value = false;
  if (!nav && !leave) return;
  // 放弃前把当前改动存入本地草稿，之后仍可进入恢复
  saveDraftNow();
  dirty.value = false;
  if (nav) nav();
  else if (leave) leave();
}
function cancelLeave() {
  const cancel = pendingLeave;
  pendingNav = null;
  pendingLeave = null;
  leaveModalVisible.value = false;
  // 留在当前文档继续编辑，dirty 保持不变
  if (cancel) cancel(false);
}

// 草稿恢复确认
const recoverModalVisible = ref(false);
let pendingRecover: DraftData | null = null;
function confirmRecover() {
  if (pendingRecover && markdownEditorRef.value) {
    markdownEditorRef.value.setContent(pendingRecover.markdown);
  }
  docForm.markdown = pendingRecover?.markdown || docForm.markdown;
  docForm.title = pendingRecover?.title || docForm.title;
  pendingRecover = null;
  recoverModalVisible.value = false;
  dirty.value = true;
}
function discardDraft() {
  if (selected.value) clearDraft(selected.value.name);
  pendingRecover = null;
  recoverModalVisible.value = false;
}

// 进入文档后：若存在本地草稿且与已保存内容不同，提示恢复
function offerDraftRecovery(docName: string, loadedRaw: string) {
  const draft = getLocalDraft(docName);
  if (!draft) return;
  if (draft.markdown.trim() === (loadedRaw || "").trim()) {
    // 草稿与已保存一致，无恢复价值，静默清理
    clearDraft(docName);
    return;
  }
  pendingRecover = draft;
  recoverModalVisible.value = true;
}

// 自动保存草稿定时器：5s 一次，仅在“有改动”时写入
let draftTimer: ReturnType<typeof setInterval> | null = null;

function onBeforeUnload(e: BeforeUnloadEvent) {
  if (!dirty.value) return;
  saveDraftNow();
  e.preventDefault();
  e.returnValue = "";
}
onMounted(() => {
  window.addEventListener("beforeunload", onBeforeUnload);
  draftTimer = setInterval(() => {
    if (dirty.value) saveDraftNow();
  }, 5000);
});
onBeforeUnmount(() => {
  window.removeEventListener("beforeunload", onBeforeUnload);
  if (draftTimer) {
    clearInterval(draftTimer);
    draftTimer = null;
  }
});

// 左侧边栏拖拽调整宽度（默认 280px，可拖 220~600px），右侧主区随 flex 自动跟随
const sidebarWidth = ref(280);
let resizeStartX = 0;
let resizeStartWidth = 280;
function startResize(e: PointerEvent) {
  if ((e.target as HTMLElement).closest("button, a, input, select, textarea")) {
    return;
  }
  resizeStartX = e.clientX;
  resizeStartWidth = sidebarWidth.value;
  window.addEventListener("pointermove", onResizeMove);
  window.addEventListener("pointerup", onResizeEnd);
  document.body.style.cursor = "col-resize";
  document.body.style.userSelect = "none";
  window.getSelection()?.removeAllRanges();
  e.preventDefault();
}
function onResizeMove(e: PointerEvent) {
  const w = resizeStartWidth + (e.clientX - resizeStartX);
  sidebarWidth.value = Math.min(600, Math.max(220, w));
}
function onResizeEnd() {
  window.removeEventListener("pointermove", onResizeMove);
  window.removeEventListener("pointerup", onResizeEnd);
  document.body.style.cursor = "";
  document.body.style.userSelect = "";
}
onBeforeUnmount(() => {
  window.removeEventListener("pointermove", onResizeMove);
  window.removeEventListener("pointerup", onResizeEnd);
  document.body.style.cursor = "";
  document.body.style.userSelect = "";
});

// 预览大纲宽度：最小 220px、默认 260px、最大 480px，支持拖拽调整
const TOC_MIN_WIDTH = 220;
const TOC_DEFAULT_WIDTH = 260;
const TOC_MAX_WIDTH = 480;
const tocWidth = ref(TOC_DEFAULT_WIDTH);
let tocResizeStartX = 0;
let tocResizeStartWidth = TOC_DEFAULT_WIDTH;
function startTocResize(e: PointerEvent) {
  tocResizeStartX = e.clientX;
  tocResizeStartWidth = tocWidth.value;
  window.addEventListener("pointermove", onTocResizeMove);
  window.addEventListener("pointerup", endTocResize);
  document.body.style.cursor = "col-resize";
  document.body.style.userSelect = "none";
  window.getSelection()?.removeAllRanges();
  e.preventDefault();
}
function onTocResizeMove(e: PointerEvent) {
  // 大纲在右侧，向左拖动变宽
  const w = tocResizeStartWidth - (e.clientX - tocResizeStartX);
  tocWidth.value = Math.min(TOC_MAX_WIDTH, Math.max(TOC_MIN_WIDTH, w));
}
function endTocResize() {
  window.removeEventListener("pointermove", onTocResizeMove);
  window.removeEventListener("pointerup", endTocResize);
  document.body.style.cursor = "";
  document.body.style.userSelect = "";
  persistLayout();
}

// 搜索
const searchKeyword = ref("");
let searchTimer: ReturnType<typeof setTimeout> | null = null;

// 编辑 / 预览（默认预览模式，编辑与只读预览由同一份 Markdown 内容驱动）
const previewMode = ref(true);

// 移动端：侧边栏抽屉开关
const mobileSidebarOpen = ref(false);
function closeMobileSidebar() {
  mobileSidebarOpen.value = false;
}

// 设置抽屉
const settingsVisible = ref(false);
const tags = ref<string[]>([]);
const tagInput = ref("");
const tagInputRef = ref<HTMLInputElement | null>(null);

// 重命名
const renameModalVisible = ref(false);
const renameTitle = ref("");
const renameTarget = ref<DocTreeNode | null>(null);

// 预览/编辑由 MarkdownEditor 的 model 属性切换，渲染交给 ByteMD
const currentEditorModel = computed(() => (previewMode.value ? "preview" : "edit"));

// 当前文档路径（知识库名 / 目录 / 文档名）
const docPath = computed(() => {
  if (!selected.value) {
    return "";
  }
  const parts: string[] = [];
  const find = (nodes: DocTreeNode[], name: string): boolean => {
    for (const node of nodes) {
      if (node.name === name) {
        parts.unshift(node.title);
        return true;
      }
      if (find(node.children || [], name)) {
        parts.unshift(node.title);
        return true;
      }
    }
    return false;
  };
  find(tree.value, selected.value.name);
  return parts.join(" / ");
});

// 当前文档行数
const lineCount = computed(() =>
  docForm.markdown ? docForm.markdown.split("\n").length : 0
);

// 当前文档作者（创建人，系统自动写入）
const docAuthor = computed(() => doc.value?.spec.author?.trim() || "-");

// 当前文档创建时间：优先后端 spec.creationTime，回退到 metadata.creationTimestamp
const createdTime = computed(() => {
  const t =
    doc.value?.spec.creationTime || doc.value?.metadata?.creationTimestamp;
  return t ? utils.date.format(t, "YYYY-MM-DD HH:mm") : "-";
});

// 当前文档更新时间：优先后端记录的 updateTime，回退到创建时间，避免显示 "-"
const updateTime = computed(() => {
  const t = doc.value?.spec.updateTime || doc.value?.metadata?.creationTimestamp;
  return t ? utils.date.format(t, "YYYY-MM-DD HH:mm") : "-";
});

const flattened = computed<FlattenedNode[]>(() => {
  const result: FlattenedNode[] = [];
  const walk = (nodes: DocTreeNode[], depth: number) => {
    nodes.forEach((node) => {
      result.push({ node, depth });
      if (expanded.value.has(node.name)) {
        walk(node.children || [], depth + 1);
      }
    });
  };
  walk(tree.value, 0);
  return result;
});

// 搜索过滤：命中节点及其所有祖先均保留
const filteredFlattened = computed<FlattenedNode[]>(() => {
  const kw = searchKeyword.value.trim().toLowerCase();
  if (!kw) {
    return flattened.value;
  }
  const matched = new Set<string>();
  const collect = (nodes: DocTreeNode[], ancestors: string[]) => {
    nodes.forEach((node) => {
      const chain = [...ancestors, node.name];
      if (node.title.toLowerCase().includes(kw)) {
        chain.forEach((name) => matched.add(name));
      }
      collect(node.children || [], chain);
    });
  };
  collect(tree.value, []);
  return flattened.value.filter((item) => matched.has(item.node.name));
});

// ===== 目录多选 / 批量操作 =====
const multiSelect = ref(false);
const multiSelected = ref<Set<string>>(new Set());
const batchRunning = ref(false);

const allSelected = computed(
  () =>
    filteredFlattened.value.length > 0 &&
    filteredFlattened.value.every((item) => multiSelected.value.has(item.node.name))
);

function toggleMultiSelect() {
  multiSelect.value = !multiSelect.value;
  if (!multiSelect.value) {
    multiSelected.value = new Set();
  }
}

function isMultiSelected(name: string) {
  return multiSelected.value.has(name);
}

function toggleSelectNode(node: DocTreeNode) {
  const next = new Set(multiSelected.value);
  if (next.has(node.name)) {
    next.delete(node.name);
  } else {
    next.add(node.name);
  }
  multiSelected.value = next;
}

function toggleSelectAll() {
  if (allSelected.value) {
    multiSelected.value = new Set();
    return;
  }
  multiSelected.value = new Set(
    filteredFlattened.value.map((item) => item.node.name)
  );
}

// 若同时选中了父子节点，只保留祖先，避免重复请求
function dropDescendants(names: string[]) {
  const selectedSet = new Set(names);
  const parentOf = new Map<string, string | undefined>();
  const walk = (nodes: DocTreeNode[], parent?: string) => {
    nodes.forEach((n) => {
      parentOf.set(n.name, parent ?? n.parentName);
      if (n.children?.length) walk(n.children, n.name);
    });
  };
  walk(tree.value);
  return names.filter((name) => {
    let parent = parentOf.get(name);
    while (parent) {
      if (selectedSet.has(parent)) return false;
      parent = parentOf.get(parent);
    }
    return true;
  });
}

async function runBatched(names: string[], task: (name: string) => Promise<unknown>) {
  const concurrency = Math.min(4, names.length);
  let cursor = 0;
  let ok = 0;
  let fail = 0;
  const worker = async () => {
    while (cursor < names.length) {
      const name = names[cursor++];
      try {
        await task(name);
        ok += 1;
      } catch {
        fail += 1;
      }
    }
  };
  await Promise.all(Array.from({ length: concurrency }, () => worker()));
  return { ok, fail };
}

async function batchPublish() {
  const names = dropDescendants(Array.from(multiSelected.value));
  if (!names.length) return;
  batchRunning.value = true;
  try {
    const { ok, fail } = await runBatched(names, (name) =>
      axiosInstance.post(
        `${API_PREFIX}/knowledgebases/${kbName}/docs/${name}/publish`
      )
    );
    if (fail) {
      Toast.warning(`发布完成：成功 ${ok} 篇，失败 ${fail} 篇`);
    } else {
      Toast.success(`已发布 ${ok} 篇文档`);
    }
    await loadTree();
    multiSelected.value = new Set();
  } finally {
    batchRunning.value = false;
  }
}

function batchRemove() {
  const names = dropDescendants(Array.from(multiSelected.value));
  if (!names.length) return;
  Dialog.warning({
    title: "批量删除文档",
    description: `确定删除选中的 ${names.length} 篇文档吗？其子文档将一并删除，此操作不可恢复。`,
    confirmText: "删除",
    cancelText: "取消",
    onConfirm: async () => {
      batchRunning.value = true;
      try {
        const { ok, fail } = await runBatched(names, (name) =>
          axiosInstance.delete(
            `${API_PREFIX}/knowledgebases/${kbName}/docs/${name}`
          )
        );
        if (fail) {
          Toast.warning(`删除完成：成功 ${ok} 篇，失败 ${fail} 篇`);
        } else {
          Toast.success(`已删除 ${ok} 篇文档`);
        }
        if (selected.value && names.includes(selected.value.name)) {
          selected.value = null;
          doc.value = null;
        }
        await loadTree();
        multiSelected.value = new Set();
        if (!tree.value.length) {
          multiSelect.value = false;
        }
      } finally {
        batchRunning.value = false;
      }
    },
  });
}

function isExpanded(node: DocTreeNode) {
  return expanded.value.has(node.name);
}

// ===== 预览模式右侧大纲 =====
interface TocEntry {
  index: number;
  level: number;
  text: string;
  depth: number;
  hasChildren: boolean;
  /** 最近一层上级标题下标，顶层为 null */
  parent: number | null;
}

const editorAreaRef = ref<HTMLElement | null>(null);
const tocEntries = ref<TocEntry[]>([]);
const activeTocIndex = ref(-1);
const collapsedToc = ref<Set<number>>(new Set());
// 整个大纲面板的收起状态：收起后靠右侧边条点击展开
const tocCollapsed = ref(false);
let tocObserver: MutationObserver | null = null;
let tocScrollSpy: IntersectionObserver | null = null;
let tocRebuildTimer: ReturnType<typeof setTimeout> | null = null;

const TOC_HEADINGS =
  ".bytemd-preview .markdown-body h1, .bytemd-preview .markdown-body h2, " +
  ".bytemd-preview .markdown-body h3, .bytemd-preview .markdown-body h4";

const tocVisible = computed(() => {
  const result: TocEntry[] = [];
  let hideDeeperThan: number | null = null;
  for (const item of tocEntries.value) {
    if (hideDeeperThan !== null) {
      if (item.level > hideDeeperThan) continue;
      hideDeeperThan = null;
    }
    result.push(item);
    if (item.hasChildren && collapsedToc.value.has(item.index)) {
      hideDeeperThan = item.level;
    }
  }
  return result;
});

// 层级竖线：每个已展开的父级画一条贯穿其全部可见后代的连续竖线，
// 避免子级换到更深的缩进列后，上级线条出现断口。
const TOC_ROW_HEIGHT = 30;
const tocGuides = computed(() => {
  const list = tocVisible.value;
  const guides: { key: number; left: number; top: number; height: number }[] = [];
  list.forEach((parent, i) => {
    if (!parent.hasChildren) return;
    let last = i;
    for (let j = i + 1; j < list.length; j++) {
      if (list[j].depth <= parent.depth) break;
      last = j;
    }
    if (last === i) return;
    guides.push({
      key: parent.index,
      // 对齐父级三角形的中心：列表左内边距 8 + 条目内 caret 中心 (16 + depth * 14)
      left: 24 + parent.depth * 14,
      top: (i + 1) * TOC_ROW_HEIGHT,
      height: (last - i) * TOC_ROW_HEIGHT,
    });
  });
  return guides;
});

function rebuildToc() {
  const root = editorAreaRef.value;
  if (!root) return;
  const headings = Array.from(root.querySelectorAll<HTMLElement>(TOC_HEADINGS));
  const entries: TocEntry[] = [];
  const levelStack: { level: number; index: number }[] = [];
  headings.forEach((el, index) => {
    const level = Number(el.tagName.substring(1));
    while (levelStack.length && levelStack[levelStack.length - 1].level >= level) {
      levelStack.pop();
    }
    el.dataset.tocIndex = String(index);
    entries.push({
      index,
      level,
      text: (el.textContent || "").trim(),
      depth: levelStack.length,
      hasChildren: false,
      parent: levelStack.length ? levelStack[levelStack.length - 1].index : null,
    });
    levelStack.push({ level, index });
  });
  for (let i = 0; i < entries.length - 1; i++) {
    if (entries[i + 1].level > entries[i].level) {
      entries[i].hasChildren = true;
    }
  }
  tocEntries.value = entries;
  if (activeTocIndex.value < 0 && entries.length) {
    activeTocIndex.value = 0;
  }
  setupTocScrollSpy();
}

function scheduleRebuildToc() {
  if (!previewMode.value) return;
  if (tocRebuildTimer) clearTimeout(tocRebuildTimer);
  tocRebuildTimer = setTimeout(() => {
    rebuildToc();
  }, 200);
}

/**
 * 滚动位置跟踪：用 IntersectionObserver 监听正文标题进入预览容器顶部区域，
 * 比 scroll 事件更可靠（不依赖滚动事件是否被派发）。
 */
function setupTocScrollSpy() {
  const root = editorAreaRef.value;
  const preview = root?.querySelector<HTMLElement>(".bytemd-preview");
  if (!preview) return;
  if (tocScrollSpy) {
    tocScrollSpy.disconnect();
    tocScrollSpy = null;
  }
  const headings = Array.from(
    preview.querySelectorAll<HTMLElement>(
      ".markdown-body h1, .markdown-body h2, .markdown-body h3, .markdown-body h4"
    )
  );
  if (!headings.length) return;
  tocScrollSpy = new IntersectionObserver(
    (entries) => {
      const hit = entries
        .filter((entry) => entry.isIntersecting)
        .sort((a, b) => a.boundingClientRect.top - b.boundingClientRect.top)[0];
      if (!hit) return;
      const index = Number((hit.target as HTMLElement).dataset.tocIndex);
      if (!Number.isNaN(index)) {
        activeTocIndex.value = index;
      }
    },
    { root: preview, rootMargin: "0px 0px -75% 0px", threshold: 0 }
  );
  headings.forEach((heading) => tocScrollSpy?.observe(heading));
}

function scrollToHeading(index: number) {
  activeTocIndex.value = index;
  const root = editorAreaRef.value;
  const el = root?.querySelector<HTMLElement>(
    `.bytemd-preview .markdown-body [data-toc-index="${index}"]`
  );
  el?.scrollIntoView({ behavior: "smooth", block: "start" });
}

function toggleTocCollapse(index: number) {
  const next = new Set(collapsedToc.value);
  if (next.has(index)) {
    next.delete(index);
  } else {
    next.add(index);
  }
  collapsedToc.value = next;
}

/**
 * 手风琴：只展开当前激活章节的祖先链，其余含子级的分组全部收起。
 * 滚动或点击跳转到某一章节时触发。
 */
function syncTocAccordion(index: number) {
  const byIndex = new Map(tocEntries.value.map((entry) => [entry.index, entry]));
  // 当前章节本身（若有子级）与它的整条祖先链保持展开
  const expandedAncestors = new Set<number>([index]);
  let current = byIndex.get(index);
  while (current && current.parent !== null) {
    expandedAncestors.add(current.parent);
    current = byIndex.get(current.parent);
  }
  const next = new Set<number>();
  for (const entry of tocEntries.value) {
    if (entry.hasChildren && !expandedAncestors.has(entry.index)) {
      next.add(entry.index);
    }
  }
  collapsedToc.value = next;
}

watch(activeTocIndex, (index) => {
  if (!previewMode.value || index < 0) return;
  syncTocAccordion(index);
});

function startTocObserver() {
  const root = editorAreaRef.value;
  if (!root) {
    setTimeout(startTocObserver, 200);
    return;
  }
  const preview = root.querySelector(".bytemd-preview");
  if (!preview) {
    // 编辑器是异步组件，首次渲染时预览容器可能还不存在。
    // 先观察主区域子树，等预览容器出现后再真正挂载。
    if (tocObserver) tocObserver.disconnect();
    tocObserver = new MutationObserver(() => {
      if (root.querySelector(".bytemd-preview")) {
        startTocObserver();
      }
    });
    tocObserver.observe(root, { childList: true, subtree: true });
    return;
  }
  if (tocObserver) tocObserver.disconnect();
  tocObserver = new MutationObserver(() => scheduleRebuildToc());
  tocObserver.observe(preview, { childList: true, subtree: true });
  scheduleRebuildToc();
}

function stopTocObserver() {
  if (tocObserver) {
    tocObserver.disconnect();
    tocObserver = null;
  }
  if (tocScrollSpy) {
    tocScrollSpy.disconnect();
    tocScrollSpy = null;
  }
  tocEntries.value = [];
  activeTocIndex.value = -1;
}

watch(previewMode, async (isPreview) => {
  if (isPreview) {
    await nextTick();
    startTocObserver();
  } else {
    stopTocObserver();
  }
});

// 切换文档后预览内容会被重新渲染，需要重新挂载大纲观察器
watch(
  () => doc.value?.metadata?.name,
  async () => {
    if (!previewMode.value) return;
    await nextTick();
    startTocObserver();
  }
);

onBeforeUnmount(() => {
  stopTocObserver();
  if (tocRebuildTimer) {
    clearTimeout(tocRebuildTimer);
    tocRebuildTimer = null;
  }
  window.removeEventListener("pointermove", onTocResizeMove);
  window.removeEventListener("pointerup", endTocResize);
  document.body.style.cursor = "";
  document.body.style.userSelect = "";
});

function toggleExpand(node: DocTreeNode) {
  if (expanded.value.has(node.name)) {
    expanded.value.delete(node.name);
  } else {
    expanded.value.add(node.name);
  }
}

function toggleExpandAll() {
  allExpanded.value = !allExpanded.value;
  expanded.value.clear();
  if (allExpanded.value) {
    const collect = (nodes: DocTreeNode[]) => {
      nodes.forEach((node) => {
        if ((node.children || []).length) {
          expanded.value.add(node.name);
          collect(node.children || []);
        }
      });
    };
    collect(tree.value);
  }
}

function hasChildren(node: DocTreeNode) {
  return (node.children || []).length > 0;
}

// 在文档树中按 name 查找节点，返回节点及祖先链（自顶向下）
function findNodeInTree(
  nodes: DocTreeNode[],
  name: string,
  ancestors: DocTreeNode[] = []
): { node: DocTreeNode; ancestors: DocTreeNode[] } | null {
  for (const node of nodes) {
    if (node.name === name) {
      return { node, ancestors };
    }
    if (node.children?.length) {
      const found = findNodeInTree(node.children, name, [...ancestors, node]);
      if (found) return found;
    }
  }
  return null;
}

// 返回文档树中第一个叶子文章节点及祖先链（自顶向下）
function findFirstLeaf(
  nodes: DocTreeNode[],
  ancestors: DocTreeNode[] = []
): { node: DocTreeNode; ancestors: DocTreeNode[] } | null {
  for (const node of nodes) {
    if (!node.children?.length) {
      return { node, ancestors };
    }
    const found = findFirstLeaf(node.children, [...ancestors, node]);
    if (found) return found;
  }
  return null;
}

const moveOptions = computed(() => {
  if (!selected.value) {
    return [];
  }
  const excluded = new Set<string>();
  collectSubtree(selected.value, excluded);
  return flattened.value
    .filter((item) => !excluded.has(item.node.name))
    .map((item) => ({
      label: `${"\u3000".repeat(item.depth)}${item.node.title}`,
      value: item.node.name,
    }));
});

// 移动目标位置（树形，排除当前节点及其子树）
const moveTargets = computed(() => {
  if (!selected.value) {
    return [];
  }
  const excluded = new Set<string>();
  collectSubtree(selected.value, excluded);
  return flattened.value.filter((item) => !excluded.has(item.node.name));
});

function collectSubtree(node: DocTreeNode, set: Set<string>) {
  set.add(node.name);
  (node.children || []).forEach((child) => collectSubtree(child, set));
}

// ===== 拖拽移动（同级排序 / 拖到其他目录下 / 拖到空白处移至顶层） =====
type DropPosition = "before" | "child" | "after" | "top";

const dragState = reactive({
  dragging: false,
  fromName: "",
  targetName: "", // 当前悬停的目标节点
  position: "child" as DropPosition, // 目标处的放置位置：之前 / 作为子级 / 之后 / 顶层
  targetTop: false, // 悬停到空白区域 → 移动到顶层
});

// 被拖拽节点的整棵子树，用于排除这些节点作为放置目标
const dragSubtree = computed(() => {
  const set = new Set<string>();
  const fromName = dragState.fromName;
  if (!fromName) {
    return set;
  }
  const find = (nodes: DocTreeNode[]): boolean => {
    for (const node of nodes) {
      if (node.name === fromName) {
        collectSubtree(node, set);
        return true;
      }
      if (find(node.children || [])) {
        return true;
      }
    }
    return false;
  };
  find(tree.value);
  return set;
});

function canDropTarget(node: DocTreeNode) {
  if (!dragState.dragging) {
    return false;
  }
  return node.name !== dragState.fromName && !dragSubtree.value.has(node.name);
}

// 根据悬停纵向位置判断放置位置：上 30% 之前、中间 40% 子级、下 30% 之后
function zoneFor(e: DragEvent): DropPosition {
  const el = e.currentTarget as HTMLElement | null;
  if (!el || el.clientHeight <= 0) {
    return "child";
  }
  const ratio = e.offsetY / el.clientHeight;
  if (ratio < 0.3) {
    return "before";
  }
  if (ratio > 0.7) {
    return "after";
  }
  return "child";
}

function onDragStart(e: DragEvent, node: DocTreeNode) {
  dragState.fromName = node.name;
  dragState.dragging = true;
  dragState.targetName = "";
  dragState.position = "child";
  dragState.targetTop = false;
  if (e.dataTransfer) {
    e.dataTransfer.effectAllowed = "move";
    e.dataTransfer.setData("text/plain", node.name);
  }
}

function onDragEnter(e: DragEvent, node: DocTreeNode) {
  if (canDropTarget(node)) {
    dragState.targetName = node.name;
    dragState.position = "child";
    dragState.targetTop = false;
  }
}

function onDragOver(e: DragEvent, node: DocTreeNode) {
  if (!canDropTarget(node)) {
    if (e.dataTransfer) {
      e.dataTransfer.dropEffect = "none";
    }
    if (dragState.targetName === node.name) {
      dragState.targetName = "";
    }
    // 阻止冒泡，避免悬停在无效节点时被容器误判为「拖到顶层」
    e.stopPropagation();
    return;
  }
  e.preventDefault();
  e.stopPropagation();
  if (e.dataTransfer) {
    e.dataTransfer.dropEffect = "move";
  }
  dragState.targetName = node.name;
  dragState.position = zoneFor(e);
}

function onDropOnNode(e: DragEvent, node: DocTreeNode) {
  e.preventDefault();
  e.stopPropagation();
  if (!dragState.dragging || dragState.targetName !== node.name) {
    resetDrag();
    return;
  }
  performMove(dragState.position, node);
}

function onListDragOver(e: DragEvent) {
  if (!dragState.dragging) {
    return;
  }
  e.preventDefault();
  dragState.targetTop = true;
  dragState.targetName = "";
  if (e.dataTransfer) {
    e.dataTransfer.dropEffect = "move";
  }
}

function onListDrop(e: DragEvent) {
  if (!dragState.dragging) {
    return;
  }
  e.preventDefault();
  if (dragState.targetTop) {
    performMove("top", undefined);
  } else {
    resetDrag();
  }
}

function resetDrag() {
  dragState.dragging = false;
  dragState.fromName = "";
  dragState.targetName = "";
  dragState.position = "child";
  dragState.targetTop = false;
}

function onDragEnd() {
  resetDrag();
}

async function performMove(
  position: DropPosition,
  target: DocTreeNode | undefined
) {
  const movedName = dragState.fromName;
  resetDrag();
  if (!movedName) {
    return;
  }

  let parentName: string | null = null;
  let beforeName: string | null = null;
  let afterName: string | null = null;

  if (position === "top") {
    parentName = null;
  } else if (position === "child") {
    if (!target) {
      return;
    }
    parentName = target.name;
  } else {
    if (!target) {
      return;
    }
    parentName = target.parentName || null;
    if (position === "before") {
      beforeName = target.name;
    } else {
      afterName = target.name;
    }
  }

  try {
    await axiosInstance.post(
      `${API_PREFIX}/knowledgebases/${kbName}/docs/${movedName}/move`,
      { parentName, beforeName, afterName }
    );
    const tip =
      position === "top"
        ? "文档已移动到顶层"
        : position === "child"
          ? `文档已移入「${target?.title}」`
          : position === "before"
            ? `文档已移动到「${target?.title}」之前`
            : `文档已移动到「${target?.title}」之后`;
    Toast.success(tip);
    // 展开移动后的父级，便于查看结果
    if (position === "child") {
      if (target) {
        expanded.value.add(target.name);
      }
    } else if (position !== "top" && target?.parentName) {
      toggleExpandAllDir(target.parentName);
    }
    if (selected.value?.name === movedName && doc.value) {
      doc.value.spec.parentName = parentName || undefined;
    }
    await loadTree();
  } catch (err) {
    Toast.error("移动失败，请重试");
  }
}

// 展开 parentName 节点及其到根的所有祖先，确保移动后可见
function toggleExpandAllDir(parentName: string) {
  const expandPath = (nodes: DocTreeNode[], name: string): boolean => {
    for (const node of nodes) {
      if (node.name === name) {
        return true;
      }
      if (expandPath(node.children || [], name)) {
        expanded.value.add(node.name);
        return true;
      }
    }
    return false;
  };
  expandPath(tree.value, parentName);
}

function phaseLabel(phase?: string) {
  if (phase === "published") {
    return "已发布";
  }
  if (phase === "archived") {
    return "已归档";
  }
  return "草稿";
}

// 兼容旧数据：content 若为完整 HTML 文档（历史版本以 HTML 保存），则转回 Markdown
function normalizeContent(content: string): string {
  if (!content) {
    return "";
  }
  const trimmed = content.trimStart();
  // 仅当内容以块级标签开头（真正的 HTML 文档）时才转换，避免误判 Markdown
  if (/^<(p|div|h[1-6]|ul|ol|table|blockquote|pre|section|article)\b/i.test(trimmed)) {
    return htmlToMarkdown(content);
  }
  // 兼容历史误转义：去除 turndown 批量引入的转义字符
  return unescapeTurndown(content);
}

// 去除 turndown 转换时批量引入的转义字符（\*、\|、\` 等），仅在批量出现时处理
function unescapeTurndown(content: string): string {
  const matches = content.match(/\\[*_`|\[\]()#+\-~]/g);
  if (!matches || matches.length < 3) {
    return content;
  }
  return content
    .replace(/\\\*/g, "*")
    .replace(/\\_/g, "_")
    .replace(/\\`/g, "`")
    .replace(/\\\|/g, "|")
    .replace(/\\\[/g, "[")
    .replace(/\\\]/g, "]")
    .replace(/\\\(/g, "(")
    .replace(/\\\)/g, ")")
    .replace(/\\#/g, "#")
    .replace(/\\\+/g, "+")
    .replace(/\\-/g, "-")
    .replace(/\\~/g, "~");
}

function formatDate(time?: string) {
  if (!time) return "-";
  return utils.date.format(time, "YYYY-MM-DD");
}

// ===== 编辑模式自动保存 =====
// 规则：仅在编辑模式下、内容确有修改（dirty）时自动保存；预览模式不保存。
let autoSaveTimer: ReturnType<typeof setTimeout> | null = null;
let autoSaveHintTimer: ReturnType<typeof setTimeout> | null = null;
const autoSaveState = ref<"idle" | "pending" | "saving" | "saved">("idle");

function scheduleAutoSave(delay = 1200) {
  if (previewMode.value || !selected.value || !dirty.value) return;
  if (autoSaveTimer) clearTimeout(autoSaveTimer);
  autoSaveState.value = "pending";
  autoSaveTimer = setTimeout(() => {
    void runAutoSave();
  }, delay);
}

async function runAutoSave(force = false) {
  if (autoSaveTimer) {
    clearTimeout(autoSaveTimer);
    autoSaveTimer = null;
  }
  if ((previewMode.value && !force) || !selected.value) return;
  if (saving.value) {
    scheduleAutoSave(800);
    return;
  }
  if (!computeDirty()) {
    autoSaveState.value = "idle";
    return;
  }
  autoSaveState.value = "saving";
  try {
    await saveDoc(true);
    autoSaveState.value = computeDirty() ? "pending" : "saved";
    if (computeDirty()) {
      scheduleAutoSave(600);
    } else if (autoSaveState.value === "saved") {
      // “已自动保存”提示 3 秒后自动淡出，避免长期驻留
      if (autoSaveHintTimer) clearTimeout(autoSaveHintTimer);
      autoSaveHintTimer = setTimeout(() => {
        if (autoSaveState.value === "saved") autoSaveState.value = "idle";
      }, 3000);
    }
  } catch (err) {
    autoSaveState.value = "idle";
    console.error("自动保存失败", err);
  }
}

// 标题变化同样纳入自动保存
watch(
  () => docForm.title,
  () => {
    if (!selected.value) return;
    dirty.value = computeDirty();
    scheduleAutoSave();
  }
);

// 从编辑切到预览时，把尚未落盘的改动立即保存一次
watch(previewMode, (isPreview) => {
  if (isPreview && dirty.value) {
    void runAutoSave(true);
  }
});

function onMarkdownUpdate(markdown: string) {
  docForm.markdown = markdown;
  dirty.value = computeDirty();
  scheduleAutoSave();
}

function scrollEditorToTop() {
  markdownEditorRef.value?.scrollToTop();
}

function onSearchInput() {
  if (searchTimer) clearTimeout(searchTimer);
  searchTimer = setTimeout(() => {
    // 搜索时自动展开所有节点以便查看命中结果
    expanded.value.clear();
    const collect = (nodes: DocTreeNode[]) => {
      nodes.forEach((node) => {
        if ((node.children || []).length) {
          expanded.value.add(node.name);
          collect(node.children || []);
        }
      });
    };
    collect(tree.value);
  }, 200);
}

function clearSearch() {
  searchKeyword.value = "";
}

async function loadKb() {
  const { data } = await axiosInstance.get(`${API_PREFIX}/knowledgebases/${kbName}`);
  kb.value = data;
}

async function loadTree() {
  treeLoading.value = true;
  try {
    const { data } = await axiosInstance.get(`${API_PREFIX}/knowledgebases/${kbName}/tree`);
    tree.value = data;
  } finally {
    treeLoading.value = false;
  }
}

// 切换文档（或离开页面）前若有未保存改动，先拦截确认
// 注：点侧边栏切换文档是通过改 URL query 在同一路由内完成，不走 onBeforeRouteLeave，
// 因此在这里自行拦截；确认后再真正切换。
let pendingNav: (() => void) | null = null;
function selectDoc(node: DocTreeNode) {
  const switching = selected.value && selected.value.name !== node.name;
  if (dirty.value && switching && !recoverModalVisible.value) {
    pendingNav = () => doSelectDoc(node);
    saveDraftNow();
    leaveModalVisible.value = true;
    return;
  }
  void doSelectDoc(node);
}

async function doSelectDoc(node: DocTreeNode) {
  selected.value = node;
  // 同步到 URL query，刷新后可恢复
  router.replace({ query: { ...route.query, doc: node.name } });
  docLoading.value = true;
  try {
    const { data } = await axiosInstance.get(
      `${API_PREFIX}/knowledgebases/${kbName}/docs/${node.name}`
    );
    doc.value = data;
    docForm.title = data.spec.title;
    docForm.raw = data.spec.raw || "";
    docForm.markdown = normalizeContent(data.spec.raw || "");
    docForm.slug = data.spec.slug || "";
    docForm.priority = data.spec.priority?.toString() || "";
    docForm.author = data.spec.author || "";
    docForm.cover = data.spec.cover || "";
    docForm.summary = data.spec.summary || "";
    docForm.phase = data.spec.phase || "draft";
    moveParent.value = data.spec.parentName || "";
    tags.value = data.spec.tags || [];

    previewMode.value = true;
    // 内容已通过 `:content` prop 绑定并由编辑器内部 watch 注入，
    // 这里不再手动 setContent，避免大文档重复全量渲染
    // 移动端：选中文档后自动收起目录抽屉
    closeMobileSidebar();
    // 重置未保存标记，并检查是否有本地草稿需要恢复
    dirty.value = false;
    autoSaveState.value = "idle";
    offerDraftRecovery(node.name, data.spec.raw || "");
  } finally {
    docLoading.value = false;
  }
}

async function refreshSelected() {
  if (selected.value) {
    await selectDoc(selected.value);
  }
}

async function saveDoc(silent = false) {
  if (!selected.value) {
    return;
  }
  const titleBefore = doc.value?.spec.title || "";
  saving.value = true;
  try {
    // 从 Markdown 编辑器获取最新内容：只保存 Markdown 源文，阅读页由前端实时渲染
    const markdown = markdownEditorRef.value?.getContent() || docForm.markdown;
    docForm.markdown = markdown;
    docForm.raw = markdown;
    const payload = {
      spec: {
        ...doc.value?.spec,
        knowledgeBaseName: kbName,
        title: docForm.title,
        raw: markdown,
        slug: docForm.slug.trim() || undefined,
        author: docForm.author.trim() || undefined,
        cover: docForm.cover.trim() || undefined,
        summary: docForm.summary.trim() || undefined,
        phase: docForm.phase,
        tags: tags.value,
        priority: docForm.priority === "" ? undefined : Number(docForm.priority),
      },
    };
    await axiosInstance.put(
      `${API_PREFIX}/knowledgebases/${kbName}/docs/${selected.value.name}`,
      payload
    );
    if (!silent) {
      Toast.success("文档已保存");
    }
    // 乐观更新本地 spec，避免保存后 refreshSelected 触发整篇大文档全量重渲染
    if (doc.value) {
      doc.value.spec = payload.spec;
    }
    // 标题变化会影响左侧目录显示；静默保存时只有标题变了才刷新目录树
    if (!silent || docForm.title !== titleBefore) {
      await loadTree();
    }
    // 保存成功：清除本地草稿，按最新内容重新计算未保存标记
    clearDraft(selected.value.name);
    dirty.value = computeDirty();
  } finally {
    saving.value = false;
  }
}

async function publishDoc() {
  const currentDoc = doc.value;
  const currentName = selected.value;
  if (!currentDoc || !currentName) {
    return;
  }
  await axiosInstance.post(
    `${API_PREFIX}/knowledgebases/${kbName}/docs/${currentName.name}/publish`
  );
  Toast.success("文档已发布");
  if (doc.value) {
    doc.value.spec.phase = "published";
  }
  await loadTree();
}

async function unpublishDoc() {
  const currentName = selected.value;
  if (!currentName) {
    return;
  }
  await axiosInstance.post(
    `${API_PREFIX}/knowledgebases/${kbName}/docs/${currentName.name}/unpublish`
  );
  Toast.success("已取消发布");
  if (doc.value) {
    doc.value.spec.phase = "draft";
    doc.value.spec.publishTime = undefined;
  }
  await loadTree();
}

function openMoveModal() {
  if (!selected.value || !doc.value) {
    return;
  }
  moveParent.value = doc.value.spec.parentName || "";
  moveModalVisible.value = true;
}

async function confirmMove() {
  if (!selected.value) {
    return;
  }
  await axiosInstance.post(
    `${API_PREFIX}/knowledgebases/${kbName}/docs/${selected.value.name}/move`,
    {
      parentName: moveParent.value || null,
    }
  );
  Toast.success("文档已移动");
  moveModalVisible.value = false;
  if (doc.value) {
    doc.value.spec.parentName = moveParent.value || undefined;
  }
  await loadTree();
}

// 复制文档：创建新文档并复制内容
async function duplicateDoc() {
  if (!selected.value || !doc.value) {
    return;
  }
  const payload = {
    metadata: { name: utils.id.uuid() },
    spec: {
      knowledgeBaseName: kbName,
      title: `${doc.value.spec.title} 副本`,
      slug: doc.value.spec.slug ? `${doc.value.spec.slug}-copy` : undefined,
      raw: doc.value.spec.raw,
      parentName: doc.value.spec.parentName,
      priority: doc.value.spec.priority,
      tags: doc.value.spec.tags,
    },
  };
  await axiosInstance.post(`${API_PREFIX}/knowledgebases/${kbName}/docs`, payload);
  Toast.success("文档已复制");
  await loadTree();
}

function openCreateDoc() {
  parentTarget.value = selected.value;
  createTitle.value = "";
  createModalVisible.value = true;
}

function createChild(node: DocTreeNode) {
  parentTarget.value = node;
  createTitle.value = "";
  createModalVisible.value = true;
}

async function createDoc() {
  if (!createTitle.value) {
    Toast.warning("请填写文档标题");
    return;
  }
  const parentName = parentTarget.value ? parentTarget.value.name : undefined;
  await axiosInstance.post(`${API_PREFIX}/knowledgebases/${kbName}/docs`, {
    metadata: { name: utils.id.uuid() },
    spec: {
      title: createTitle.value,
      parentName,
    },
  });
  Toast.success("文档已创建");
  createModalVisible.value = false;
  await loadTree();
}

function removeDoc() {
  if (!selected.value) {
    return;
  }
  removeNode(selected.value);
}

// 从目录树中乐观移除节点（含其子树），避免删除后刷新树接口异常时 UI 不更新
function removeNodeFromTree(name: string) {
  const remove = (nodes: DocTreeNode[]): boolean => {
    for (let i = nodes.length - 1; i >= 0; i--) {
      const n = nodes[i];
      if (n.name === name) {
        nodes.splice(i, 1);
        return true;
      }
      if (n.children?.length && remove(n.children)) {
        return true;
      }
    }
    return false;
  };
  remove(tree.value);
}

function removeNode(node: DocTreeNode) {
  Dialog.warning({
    title: "删除文档",
    description: `确定删除「${node.title}」吗？其子文档将一并删除，此操作不可恢复。`,
    confirmText: "删除",
    cancelText: "取消",
    onConfirm: async () => {
      try {
        await axiosInstance.delete(
          `${API_PREFIX}/knowledgebases/${kbName}/docs/${node.name}`
        );
        Toast.success("文档已删除");
        removeNodeFromTree(node.name);
        if (selected.value?.name === node.name) {
          selected.value = null;
          doc.value = null;
        }
        try {
          await loadTree();
        } catch (err) {
          console.error("删除后刷新目录树失败，已使用本地乐观更新结果", err);
        }
      } catch (err) {
        Toast.error(`删除失败：${(err as Error)?.message || err}`);
        console.error(err);
      }
    },
  });
}

// ===== 重命名 =====
function openRename(node: DocTreeNode) {
  renameTarget.value = node;
  renameTitle.value = node.title;
  renameModalVisible.value = true;
}

async function confirmRename() {
  const target = renameTarget.value;
  const title = renameTitle.value.trim();
  if (!target || !title) {
    Toast.warning("请输入文档标题");
    return;
  }
  try {
    const { data } = await axiosInstance.get(
      `${API_PREFIX}/knowledgebases/${kbName}/docs/${target.name}`
    );
    const payload = {
      spec: {
        ...data.spec,
        title,
      },
    };
    await axiosInstance.put(
      `${API_PREFIX}/knowledgebases/${kbName}/docs/${target.name}`,
      payload
    );
    Toast.success("文档已重命名");
    renameModalVisible.value = false;
    if (doc.value) {
      doc.value.spec.title = title;
    }
    docForm.title = title;
    await loadTree();
  } catch (err) {
    Toast.error("重命名失败，请重试");
  }
}

function goBack() {
  router.push({ name: "KnowledgeBases" });
}

// ===== 设置抽屉 =====
function openSettings() {
  if (!doc.value) {
    return;
  }
  settingsVisible.value = true;
}

function closeSettings() {
  settingsVisible.value = false;
}

async function saveSettings() {
  if (!selected.value || !doc.value) {
    return;
  }
  if (slugConflict.value) {
    Toast.warning(`别名（slug）已被文档「${slugConflict.value}」使用，请更换`);
    return;
  }
  saving.value = true;
  try {
    const markdown = markdownEditorRef.value?.getContent() || docForm.markdown;
    const payload = {
      spec: {
        ...doc.value.spec,
        knowledgeBaseName: kbName,
        title: docForm.title,
        raw: markdown,
        slug: docForm.slug.trim() || undefined,
        author: docForm.author.trim() || undefined,
        cover: docForm.cover.trim() || undefined,
        summary: docForm.summary.trim() || undefined,
        phase: docForm.phase,
        tags: tags.value,
        priority: docForm.priority === "" ? undefined : Number(docForm.priority),
      },
    };
    await axiosInstance.put(
      `${API_PREFIX}/knowledgebases/${kbName}/docs/${selected.value.name}`,
      payload
    );
    Toast.success("文档设置已保存");

    settingsVisible.value = false;
    if (doc.value) {
      doc.value.spec = payload.spec;
    }
    await loadTree();
  } catch (err) {
    const detail = (err as { response?: { data?: { detail?: string } } })?.response
      ?.data?.detail;
    Toast.error(detail || "保存失败，请重试");
  } finally {
    saving.value = false;
  }
}

// ===== 标签输入 =====
function addTag() {
  const value = tagInput.value.trim();
  if (value && !tags.value.includes(value)) {
    tags.value.push(value);
  }
  tagInput.value = "";
}

function removeTag(tag: string) {
  tags.value = tags.value.filter((t) => t !== tag);
}

function onTagBackspace() {
  if (!tagInput.value && tags.value.length) {
    tags.value.pop();
  }
}

// ===== 封面图片上传（结合 Halo 附件上传） =====
function triggerDocCover() {
  docCoverInput.value?.click();
}

async function onDocCoverChange(e: Event) {
  const input = e.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) {
    return;
  }
  await uploadCoverFile(file, (url) => {
    docForm.cover = url;
  });
  input.value = "";
}

async function uploadCoverFile(file: File, onDone: (url: string) => void) {
  try {
    const { data } =
      await consoleApiClient.storage.attachment.uploadAttachmentForConsole({
        file,
      });
    const url = data.status?.permalink;
    if (url) {
      onDone(url);
      Toast.success("封面已上传");
    } else {
      Toast.error("上传成功但未获取到图片地址");
    }
  } catch {
    Toast.error("封面上传失败，请重试");
  }
}

// ===== 批量导入 Markdown =====
function openImportModal() {
  importParent.value = selected.value ? selected.value.name : "";
  importFiles.value = [];
  importModalVisible.value = true;
}

function triggerImportFiles() {
  importFileInput.value?.click();
}

function onImportFilesChange(e: Event) {
  const input = e.target as HTMLInputElement;
  const files = Array.from(input.files || []).filter((f) =>
    f.name.toLowerCase().endsWith(".md")
  );
  importFiles.value = [...importFiles.value, ...files];
  input.value = "";
}

function removeImportFile(index: number) {
  importFiles.value.splice(index, 1);
}

async function confirmImport() {
  if (!importFiles.value.length) {
    Toast.warning("请选择要导入的 Markdown 文件");
    return;
  }
  importing.value = true;
  try {
    const form = new FormData();
    if (importParent.value) {
      form.append("parentName", importParent.value);
    }
    importFiles.value.forEach((file) => form.append("files", file));
    const { data } = await axiosInstance.post(
      `${API_PREFIX}/knowledgebases/${kbName}/docs/import`,
      form
    );
    Toast.success(`已导入 ${data.count} 篇文档`);
    importModalVisible.value = false;
    importFiles.value = [];
    await loadTree();
  } catch {
    Toast.error("导入失败，请重试");
  } finally {
    importing.value = false;
  }
}

// 持久化布局状态：目录展开 / 侧边栏宽度
watch(
  () => Array.from(expanded.value),
  () => persistLayout(),
  { deep: true }
);
watch(sidebarWidth, () => persistLayout());

// 监听文档正文 / 标题变化以维护“未保存”标记
watch(
  () => [docForm.markdown, docForm.title],
  () => {
    dirty.value = computeDirty();
  }
);

onMounted(async () => {
  restoreLayout();
  await Promise.all([loadKb(), loadTree()]);
  if (!tree.value.length) return;
  // 从 URL query 恢复当前选中的文档（刷新记忆）；无指定时默认打开第一篇文章
  const docName = route.query.doc as string | undefined;
  const hit = docName
    ? findNodeInTree(tree.value, docName)
    : findFirstLeaf(tree.value);
  if (hit) {
    // 展开所有祖先节点
    hit.ancestors.forEach((a) => expanded.value.add(a.name));
    await selectDoc(hit.node);
  }
});
</script>

<template>
  <div class="kb-detail">
    <!-- 移动端顶部栏：返回 + 标题 + 目录（桌面端隐藏） -->
    <div class="mobile-topbar">
      <button class="mobile-topbar-btn" title="返回列表" @click="goBack">
        <IconArrowLeft class="h-4 w-4" />
      </button>
      <span class="mobile-topbar-title">{{ kb?.spec.displayName || "知识库详情" }}</span>
      <button class="mobile-topbar-btn" title="文档目录" @click="mobileSidebarOpen = true">
        <IconList class="h-4 w-4" />
      </button>
    </div>

    <div class="main-layout">
      <!-- 左侧边栏 -->
      <aside
        class="sidebar"
        :class="{ 'mobile-open': mobileSidebarOpen }"
        :style="{ width: sidebarWidth + 'px' }"
      >
        <!-- 顶部白色 header -->
        <div class="sidebar-top">
          <button class="back-btn" @click="goBack">
            <span class="chip">
              <svg
                class="icon"
                viewBox="0 0 1024 1024"
                fill="currentColor"
              >
                <path
                  d="M576 815.104l0-71.16799999L763.392 743.93600001a64.512 64.512 0 0 0 66.56-66.56000001l0-397.312a66.56 66.56 0 0 0-51.2-65.02400001 92.672 92.672 0 0 0-16.384 1e-8l-186.368-1e-8 0-70.65599999L769.536 144.384a136.192 136.192 0 0 1 129.024 109.056 138.752 138.752 0 0 1 0 26.112L898.56 681.47200001A132.608 132.608 0 0 1 824.32 801.79199999 116.736 116.736 0 0 1 768 815.104l-192 0z m-147.968-460.8L673.28 354.30399999a18.944 18.944 0 0 1 21.504 14.84800001 31.232 31.232 0 0 1 0 6.144L694.784 586.24a18.432 18.432 0 0 1-20.992 20.48l-245.76 0 0 4.096L428.032 798.72a18.432 18.432 0 0 1-32.256 13.312l-10.752-10.752L250.36799999 665.6l-172.54399999-172.544a18.432 18.432 0 0 1 0-29.184l247.296-246.784 70.656-70.144a18.432 18.432 0 0 1 20.992-5.632 18.432 18.432 0 0 1 11.776 19.456l0 181.76z"
                />
              </svg>
            </span>
            <span>返回知识库</span>
          </button>
          <div class="sidebar-top-title">
            <h1 class="kb-title">{{ kb?.spec.displayName || "知识库详情" }}</h1>
          </div>
        </div>

        <!-- 浅灰内容区 -->
        <div class="sidebar-body">
          <div class="section-header">
            <span class="section-title">文档目录</span>
            <div class="section-actions">
              <button
                class="icon-btn"
                :class="{ 'icon-btn-active': multiSelect }"
                :title="multiSelect ? '退出多选' : '多选'"
                @click="toggleMultiSelect"
              >
                <IconCheckboxCircle class="h-4 w-4" />
              </button>
              <button class="icon-btn" title="批量导入 Markdown" @click="openImportModal">
                <IconUpload class="h-4 w-4" />
              </button>
              <button class="icon-btn" title="新建文档" @click="openCreateDoc">
                <IconAddCircle class="h-4 w-4" />
              </button>
              <button
                class="icon-btn"
                :title="allExpanded ? '全部折叠' : '全部展开'"
                @click="toggleExpandAll"
              >
                <IconArrowDown v-if="allExpanded" class="h-4 w-4" />
                <IconArrowRight v-else class="h-4 w-4" />
              </button>
            </div>
          </div>

          <div class="search-box">
            <IconSearch class="search-icon" />
            <input
              v-model="searchKeyword"
              type="text"
              placeholder="搜索文档标题..."
              @input="onSearchInput"
            />
            <button v-if="searchKeyword" class="search-clear" @click="clearSearch">
              <IconClose class="h-3.5 w-3.5" />
            </button>
          </div>

          <!-- 多选批量操作条 -->
          <div v-if="multiSelect" class="batch-bar">
            <label class="batch-all" title="全选/取消全选">
              <input type="checkbox" :checked="allSelected" @change="toggleSelectAll" />
            </label>
            <span class="batch-info">已选 {{ multiSelected.size }} 项</span>
            <div class="batch-actions">
              <button
                class="batch-btn publish"
                :disabled="!multiSelected.size || batchRunning"
                @click="batchPublish"
              >
                发布
              </button>
              <button
                class="batch-btn danger"
                :disabled="!multiSelected.size || batchRunning"
                @click="batchRemove"
              >
                删除
              </button>
              <button class="batch-btn" :disabled="batchRunning" @click="toggleMultiSelect">
                取消
              </button>
            </div>
          </div>

          <div
            class="tree-scroll"
            :class="{
              'drag-active': dragState.dragging,
              'drop-top': dragState.dragging && dragState.targetTop,
            }"
            @dragover="onListDragOver"
            @drop="onListDrop"
          >
            <VLoading v-if="treeLoading" />
            <VEmpty
              v-else-if="!filteredFlattened.length"
              title="暂无文档"
              message="点击「新建文档」创建第一篇文档"
            />
            <ul v-else class="tree-list">
              <li v-for="item in filteredFlattened" :key="item.node.name">
                <div
                  class="tree-node"
                  :class="{
                    selected: selected?.name === item.node.name,
                    'multi-checked':
                      multiSelect && isMultiSelected(item.node.name),
                    'dragging-source':
                      dragState.dragging && dragState.fromName === item.node.name,
                    'drop-target':
                      dragState.dragging &&
                      dragState.targetName === item.node.name &&
                      dragState.position === 'child',
                    'drop-before':
                      dragState.dragging &&
                      dragState.targetName === item.node.name &&
                      dragState.position === 'before',
                    'drop-after':
                      dragState.dragging &&
                      dragState.targetName === item.node.name &&
                      dragState.position === 'after',
                  }"
                  :style="{ paddingLeft: `${6 + item.depth * 20}px` }"
                  :draggable="!multiSelect"
                  @click="multiSelect ? toggleSelectNode(item.node) : selectDoc(item.node)"
                  @dragstart="onDragStart($event, item.node)"
                  @dragend="onDragEnd"
                  @dragenter="onDragEnter($event, item.node)"
                  @dragover="onDragOver($event, item.node)"
                  @drop="onDropOnNode($event, item.node)"
                >
                  <span
                    v-for="n in item.depth"
                    :key="'guide-' + n"
                    class="tree-guide"
                    :style="{ left: `${14 + (n - 1) * 20}px` }"
                  ></span>
                  <span
                    v-if="multiSelect"
                    class="multi-check"
                    :class="{ checked: isMultiSelected(item.node.name) }"
                  >
                    <svg
                      v-if="isMultiSelected(item.node.name)"
                      viewBox="0 0 16 16"
                      fill="none"
                    >
                      <path
                        d="M3.5 8.5l3 3 6-6"
                        stroke="currentColor"
                        stroke-width="2"
                        stroke-linecap="round"
                        stroke-linejoin="round"
                      />
                    </svg>
                  </span>
                  <button
                    v-if="hasChildren(item.node)"
                    class="expand-btn"
                    @click.stop="toggleExpand(item.node)"
                  >
                    <IconArrowDown v-if="isExpanded(item.node)" class="h-3.5 w-3.5" />
                    <IconArrowRight v-else class="h-3.5 w-3.5" />
                  </button>

                  <span class="node-icon" :class="hasChildren(item.node) ? 'folder' : 'doc'">
                    <IconFolder v-if="hasChildren(item.node)" />
                    <IconPages v-else />
                  </span>

                  <span class="node-title">{{ item.node.title }}</span>

                  <div v-if="!multiSelect" class="node-actions" @click.stop>
                    <button
                      class="action-btn"
                      title="新建子文档"
                      @click="createChild(item.node)"
                    >
                      <IconAddCircle class="h-3.5 w-3.5" />
                    </button>
                    <button
                      class="action-btn"
                      title="重命名"
                      @click="openRename(item.node)"
                    >
                      <IconRiPencilFill class="h-3.5 w-3.5" />
                    </button>
                    <button
                      class="action-btn danger"
                      title="删除"
                      @click="removeNode(item.node)"
                    >
                      <IconDeleteBin class="h-3.5 w-3.5" />
                    </button>
                  </div>
                </div>
              </li>
            </ul>
          </div>
        </div>
        <!-- 拖拽把手：调整侧边栏宽度 -->
        <div class="resize-handle" @pointerdown="startResize" title="拖动调整宽度"></div>
      </aside>

      <!-- 移动端抽屉遮罩 -->
      <div
        v-if="mobileSidebarOpen"
        class="mobile-drawer-mask"
        @click="closeMobileSidebar"
      ></div>

      <!-- 主内容区 -->
      <main class="editor-area" ref="editorAreaRef">
        <VLoading v-if="docLoading" />
        <VEmpty
          v-else-if="!doc"
          title="未选择文档"
          message="在左侧文档树中选择一篇文档开始编辑"
        />
        <template v-else>
          <!-- 工具栏行1：视图切换 + 编辑器切换 + 操作按钮 -->
          <div class="doc-toolbar">
            <div class="toolbar-left">
              <!-- 视图切换：预览在前，编辑在后 -->
              <div class="view-toggle" :class="previewMode ? 'is-preview' : 'is-edit'">
                <button
                  type="button"
                  :class="{ active: previewMode }"
                  :aria-pressed="previewMode"
                  @click="previewMode = true"
                >
                  <IconEye class="toggle-icon" />
                  <span>预览</span>
                </button>
                <button
                  type="button"
                  :class="{ active: !previewMode }"
                  :aria-pressed="!previewMode"
                  @click="previewMode = false"
                >
                  <IconRiPencilFill class="toggle-icon" />
                  <span>编辑</span>
                </button>
              </div>
            </div>

            <div class="toolbar-actions">
              <VButton
                v-if="!previewMode"
                size="sm"
                class="toolbar-btn-save"
                :loading="saving"
                @click="saveDoc()"
              >
                <template #icon>
                  <IconSave class="h-4 w-4" />
                </template>
                保存
              </VButton>
              <VButton
                v-if="doc.spec.phase === 'published'"
                size="sm"
                class="toolbar-btn-unpublish"
                @click="unpublishDoc"
              >
                <template #icon>
                  <IconRefreshLine class="h-4 w-4" />
                </template>
                取消发布
              </VButton>
              <VButton
                v-else
                size="sm"
                class="toolbar-btn-publish"
                @click="publishDoc"
              >
                <template #icon>
                  <IconSendPlaneFill class="h-4 w-4" />
                </template>
                发布
              </VButton>
              <VButton size="sm" class="toolbar-btn-move" @click="openMoveModal">
                <template #icon>
                  <IconFolder class="h-4 w-4" />
                </template>
                移动到
              </VButton>
              <VButton size="sm" class="toolbar-btn-copy" @click="duplicateDoc">
                <template #icon>
                  <IconClipboardLine class="h-4 w-4" />
                </template>
                复制
              </VButton>
              <VButton size="sm" class="toolbar-btn-delete" @click="removeDoc">
                <template #icon>
                  <IconDeleteBin class="h-4 w-4" />
                </template>
                删除
              </VButton>
              <VButton size="sm" class="toolbar-btn-settings" @click="openSettings">
                <template #icon>
                  <IconSettings class="h-4 w-4" />
                </template>
                设置
              </VButton>
            </div>
          </div>

          <!-- 编辑器：编辑=分屏实时预览，预览=ByteMD 只读 -->
          <div class="editor-wrapper">
            <div class="editor-container">
              <MarkdownEditor
                ref="markdownEditorRef"
                :content="docForm.markdown"
                :model="currentEditorModel"
                @update:content="onMarkdownUpdate"
              />
            </div>

            <!-- 预览模式右侧大纲 -->
            <template v-if="previewMode && tocVisible.length">
              <!-- 收起状态：右侧边条，点击展开 -->
              <button
                v-if="tocCollapsed"
                class="toc-handle"
                title="展开大纲"
                @click="tocCollapsed = false"
              >
                <IconArrowLeft class="h-3.5 w-3.5" />
                <span class="toc-handle-text">大纲</span>
              </button>
              <aside v-else class="toc-panel" :style="{ width: `${tocWidth}px` }">
                <div
                  class="toc-resizer"
                  title="拖动调整大纲宽度"
                  @pointerdown="startTocResize"
                ></div>
                <div class="toc-head">
                  <IconList class="h-4 w-4" />
                  <span class="toc-head-title">目录</span>
                  <button
                    class="toc-collapse"
                    title="收起大纲"
                    @click="tocCollapsed = true"
                  >
                    <IconArrowRight class="h-3.5 w-3.5" />
                  </button>
                </div>
                <div class="toc-list">
                  <span
                    v-for="guide in tocGuides"
                    :key="guide.key"
                    class="toc-guide"
                    :style="{
                      left: `${guide.left}px`,
                      top: `${guide.top}px`,
                      height: `${guide.height}px`,
                    }"
                  ></span>
                  <div
                    v-for="item in tocVisible"
                    :key="item.index"
                    class="toc-item"
                    :class="{ active: activeTocIndex === item.index }"
                    :style="{ paddingLeft: `${8 + item.depth * 14}px` }"
                    :title="item.text"
                    @click="scrollToHeading(item.index)"
                  >
                    <button
                      v-if="item.hasChildren"
                      class="toc-caret"
                      @click.stop="toggleTocCollapse(item.index)"
                    >
                      <IconArrowDown
                        v-if="!collapsedToc.has(item.index)"
                        class="h-3 w-3"
                      />
                      <IconArrowRight v-else class="h-3 w-3" />
                    </button>
                    <span v-else class="toc-caret-placeholder"></span>
                    <span class="toc-text">{{ item.text }}</span>
                  </div>
                </div>
              </aside>
            </template>
          </div>
        </template>
      </main>
    </div>

    <!-- 底部状态栏：横跨左侧目录与右侧编辑区 -->
    <div v-if="doc" class="status-bar">
      <span class="file-path" :title="docPath">
        {{ docPath || "未选择文档" }}
      </span>
      <div class="status-bar-right">
        <span
          v-if="!previewMode && autoSaveState === 'saving'"
          class="stat-item stat-saved"
        >自动保存中…</span>
        <span
          v-else-if="!previewMode && autoSaveState === 'saved'"
          class="stat-item stat-saved"
        >已自动保存</span>
        <span class="stat-item">字数 {{ wordCount }}</span>
        <span class="stat-item">行数 {{ lineCount }}</span>
        <span class="stat-item hide-mobile">作者 {{ docAuthor }}</span>
        <span class="stat-item hide-mobile">创建时间 {{ createdTime }}</span>
        <span class="stat-item hide-mobile">更新时间 {{ updateTime }}</span>
        <button class="status-btn" title="回到顶部" @click="scrollEditorToTop">
          <IconArrowUpLine class="h-3.5 w-3.5" />
          <span>回到顶部</span>
        </button>
      </div>
    </div>

    <!-- 右侧文档设置抽屉 -->
    <transition name="drawer">
      <div v-if="settingsVisible" class="settings-drawer">
        <div class="drawer-mask" @click="closeSettings"></div>
        <div class="drawer-panel">
          <div class="drawer-header">
            <span class="drawer-title">文档设置</span>
            <button class="drawer-close" @click="closeSettings">
              <IconClose class="h-4 w-4" />
            </button>
          </div>
          <div class="drawer-body">
            <div class="form-field">
              <label>文章标题</label>
              <input v-model="docForm.title" type="text" placeholder="输入文章标题" />
              <p class="help-text">修改后保存将同步更新文档名称</p>
            </div>
            <div class="form-field">
              <label>作者（创建人）</label>
              <input v-model="docForm.author" type="text" placeholder="输入作者用户名" />
              <p class="help-text">留空保存时由系统自动填入当前操作人</p>
            </div>
            <div class="form-field">
              <label>封面</label>
              <div class="cover-field">
                <div class="cover-preview">
                  <img v-if="docForm.cover" :src="docForm.cover" alt="文档封面" />
                  <span v-else class="cover-placeholder">无封面</span>
                </div>
                <div class="cover-actions">
                  <VButton size="sm" type="primary" @click="triggerDocCover">
                    <template #icon>
                      <IconUpload class="h-3.5 w-3.5" />
                    </template>
                    上传封面
                  </VButton>
                  <input
                    ref="docCoverInput"
                    type="file"
                    accept="image/*"
                    class="hidden-input"
                    @change="onDocCoverChange"
                  />
                  <button
                    v-if="docForm.cover"
                    class="cover-remove"
                    @click="docForm.cover = ''"
                  >
                    移除
                  </button>
                </div>
              </div>
              <p class="help-text">支持上传本地图片作为封面，或直接填写图片链接</p>
            </div>
            <div class="form-field">
              <label>摘要</label>
              <textarea
                v-model="docForm.summary"
                rows="3"
                placeholder="输入文档摘要"
              ></textarea>
              <p class="help-text">用于列表展示的文档简介</p>
            </div>
            <div class="form-field">
              <label>别名（slug）</label>
              <input
                v-model="docForm.slug"
                type="text"
                placeholder="doc-xxx"
                :class="{ 'input-error': slugConflict }"
              />
              <p v-if="slugConflict" class="help-text error-text">
                该别名已被文档「{{ slugConflict }}」使用，请更换其他别名
              </p>
              <p v-else class="help-text">用于生成文档的唯一链接地址，同一知识库内不可重复</p>
            </div>
            <div class="form-field">
              <label>排序权重</label>
              <input
                v-model="docForm.priority"
                type="number"
                min="0"
                placeholder="10"
              />
              <p class="help-text">数字越小排序越靠前</p>
            </div>
            <div class="form-field">
              <label>标签</label>
              <div class="tag-input" @click="tagInputRef?.focus()">
                <span v-for="tag in tags" :key="tag" class="tag-chip">
                  {{ tag }}
                  <button class="tag-remove" @click="removeTag(tag)">
                    <IconClose class="h-3 w-3" />
                  </button>
                </span>
                <input
                  ref="tagInputRef"
                  v-model="tagInput"
                  type="text"
                  placeholder="输入后按回车添加"
                  @keydown.enter.prevent="addTag"
                  @keydown.backspace="onTagBackspace"
                />
              </div>
              <p class="help-text">按回车添加新标签</p>
            </div>
            <div class="tip-card">
              <IconInformation class="tip-icon" />
              <p>合理的标签能帮助团队更好地组织和查找文档</p>
            </div>
          </div>
          <div class="drawer-footer">
            <VButton type="secondary" @click="closeSettings">取消</VButton>
            <VButton type="primary" :loading="saving" @click="saveSettings">确定</VButton>
          </div>
        </div>
      </div>
    </transition>

    <!-- 移动文档模态框 -->
    <VModal v-model:visible="moveModalVisible" title="移动文档" :width="600">
      <div class="move-modal-body">
        <p class="move-modal-tip">选择文档移动到的目标位置：</p>
        <label class="move-option" :class="{ selected: moveParent === '' }">
          <input type="radio" v-model="moveParent" value="" />
          <IconFolder class="move-option-icon" />
          <span>顶层</span>
        </label>
        <label
          v-for="item in moveTargets"
          :key="item.node.name"
          class="move-option"
          :class="{ selected: moveParent === item.node.name }"
          :style="{ paddingLeft: `${8 + item.depth * 20}px` }"
        >
          <input type="radio" v-model="moveParent" :value="item.node.name" />
          <IconFolder v-if="hasChildren(item.node)" class="move-option-icon" />
          <IconPages v-else class="move-option-icon" />
          <span>{{ item.node.title }}</span>
        </label>
      </div>
      <template #footer>
        <VSpace>
          <VButton type="secondary" @click="moveModalVisible = false">取消</VButton>
          <VButton type="primary" @click="confirmMove">确定</VButton>
        </VSpace>
      </template>
    </VModal>

    <!-- 未保存离开确认 -->
    <VModal v-model:visible="leaveModalVisible" title="放弃未保存的更改？" :width="560">
      <p class="text-sm text-[var(--md-fg-secondary)]">
        当前文档有未保存的修改。离开后内容会保留为本地草稿，稍后进入可恢复。
      </p>
      <template #footer>
        <VSpace>
          <VButton type="secondary" @click="cancelLeave">留下继续编辑</VButton>
          <VButton type="danger" @click="confirmLeave">放弃修改并离开</VButton>
        </VSpace>
      </template>
    </VModal>

    <!-- 本地草稿恢复 -->
    <VModal v-model:visible="recoverModalVisible" title="发现未保存的草稿" :width="560">
      <p class="text-sm text-[var(--md-fg-secondary)]">
        检测到该文档存在本地自动保存的未提交修改
        <span v-if="pendingRecover">（{{ new Date(pendingRecover.updatedAt).toLocaleString() }}）</span>。
        是否恢复？
      </p>
      <template #footer>
        <VSpace>
          <VButton type="secondary" @click="discardDraft">放弃草稿</VButton>
          <VButton type="primary" @click="confirmRecover">恢复草稿</VButton>
        </VSpace>
      </template>
    </VModal>

    <!-- 新建文档模态框 -->
    <VModal v-model:visible="createModalVisible" title="新建文档" :width="600">
      <FormKit
        v-model="createTitle"
        label="文档标题"
        name="createTitle"
        validation="required"
        placeholder="输入文档标题"
      />
      <p v-if="parentTarget" class="mt-2 text-sm text-[var(--md-fg-muted)]">
        将创建为「{{ parentTarget.title }}」的子文档
      </p>
      <p v-else class="mt-2 text-sm text-[var(--md-fg-muted)]">将创建为顶级文档</p>
      <template #footer>
        <VSpace>
          <VButton type="secondary" @click="createModalVisible = false">取消</VButton>
          <VButton type="primary" @click="createDoc">创建</VButton>
        </VSpace>
      </template>
    </VModal>

    <!-- 重命名文档模态框 -->
    <VModal v-model:visible="renameModalVisible" title="重命名文档" :width="600">
      <FormKit
        v-model="renameTitle"
        label="文档标题"
        name="renameTitle"
        validation="required"
        placeholder="输入新的文档标题"
      />
      <template #footer>
        <VSpace>
          <VButton type="secondary" @click="renameModalVisible = false">取消</VButton>
          <VButton type="primary" @click="confirmRename">确定</VButton>
        </VSpace>
      </template>
    </VModal>

    <!-- 批量导入 Markdown 模态框 -->
    <VModal v-model:visible="importModalVisible" title="批量导入 Markdown" :width="760">
      <div class="import-modal-body">
        <p class="import-modal-tip">选择导入到哪个目录下（设为「顶层」则导入到根目录）：</p>
        <div class="import-parent-list">
          <label class="move-option" :class="{ selected: importParent === '' }">
            <input type="radio" v-model="importParent" value="" />
            <IconFolder class="move-option-icon" />
            <span>顶层（根目录）</span>
          </label>
          <label
            v-for="item in moveTargets"
            :key="item.node.name"
            class="move-option"
            :class="{ selected: importParent === item.node.name }"
            :style="{ paddingLeft: `${8 + item.depth * 20}px` }"
          >
            <input type="radio" v-model="importParent" :value="item.node.name" />
            <IconFolder v-if="hasChildren(item.node)" class="move-option-icon" />
            <IconPages v-else class="move-option-icon" />
            <span>{{ item.node.title }}</span>
          </label>
        </div>

        <div class="import-files-area">
          <button class="import-pick-btn" type="button" @click="triggerImportFiles">
            <IconUpload class="h-4 w-4" />
            选择 .md 文件
          </button>
          <input
            ref="importFileInput"
            type="file"
            accept=".md"
            multiple
            class="hidden-input"
            @change="onImportFilesChange"
          />
          <p class="import-tip">支持多选，每个 Markdown 文件导入为一篇文档（标题取文件名）</p>
          <ul v-if="importFiles.length" class="import-file-list">
            <li v-for="(file, i) in importFiles" :key="i" class="import-file-item">
              <IconPages class="h-4 w-4" />
              <span class="import-file-name">{{ file.name }}</span>
              <button class="import-file-remove" @click="removeImportFile(i)">
                <IconClose class="h-3 w-3" />
              </button>
            </li>
          </ul>
          <p v-else class="import-empty">尚未选择文件</p>
        </div>
      </div>
      <template #footer>
        <VSpace>
          <VButton type="secondary" @click="importModalVisible = false">取消</VButton>
          <VButton type="primary" :loading="importing" @click="confirmImport">
            开始导入
          </VButton>
        </VSpace>
      </template>
    </VModal>
  </div>
</template>

<style scoped>
.kb-detail {
  display: flex;
  flex-direction: column;
  width: 100%;
  height: 100vh;
  max-height: 100vh;
  overflow: hidden;
  background: var(--md-bg);
}

/* Firefox：使用标准属性做细滚动条。
   放在 @supports 中，避免 Chromium 因设置了 scrollbar-width 而忽略下面的 ::-webkit-scrollbar 细滚动条 */
@supports not selector(::-webkit-scrollbar) {
  .kb-detail,
  .kb-detail :deep(*) {
    scrollbar-width: thin;
    scrollbar-color: rgba(148, 163, 184, 0.35) transparent;
  }
}

/* 细滚动条：确保 BitMD 预览等子组件内的滚动条也最细、低对比度 */
.kb-detail :deep(*)::-webkit-scrollbar {
  width: 5px;
  height: 5px;
}

.kb-detail :deep(*)::-webkit-scrollbar-track,
.kb-detail :deep(*)::-webkit-scrollbar-corner {
  background: transparent;
}

.kb-detail :deep(*)::-webkit-scrollbar-thumb {
  background: rgba(148, 163, 184, 0.3);
  border-radius: 9999px;
}

.kb-detail :deep(*)::-webkit-scrollbar-thumb:hover {
  background: rgba(148, 163, 184, 0.5);
}

.kb-detail :deep(*)::-webkit-scrollbar-button {
  display: none;
}

/* 隐藏 Halo Pro 的页脚，避免产生页面级滚动条（仅当前页面生效） */
:global(.main-content__footer) {
  display: none;
}

/* ========== 主布局 ========== */
.main-layout {
  flex: 1 1 auto;
  display: flex;
  min-height: 0;
}

/* ========== 左侧边栏 ========== */
.sidebar {
  position: relative;
  z-index: 1;
  flex: 0 0 auto;
  width: 280px;
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: var(--md-surface);
  border-right: 1px solid var(--md-border);
  /* 折掉任何溢出：树内容由 .tree-scroll 内部纵向滚动，边栏自身绝不滚动，
     避免 overflow-x:hidden 导致 overflow-y 被计算成 auto 而多出一条整栏滚动条 */
  overflow: hidden;
}

/* 拖拽把手：热区保留 8px 便于命中，视觉上只显示 1px 细线（悬停/拖动时出现） */
.resize-handle {
  position: absolute;
  top: 0;
  bottom: 0;
  right: 0;
  width: 8px;
  cursor: col-resize;
  z-index: 5;
  background: transparent;
}

.resize-handle::after {
  content: "";
  position: absolute;
  top: 0;
  bottom: 0;
  right: 0;
  width: 1px;
  background: transparent;
  transition: background 0.15s ease;
}

.resize-handle:hover::after,
.resize-handle:active::after {
  background: color-mix(in srgb, var(--md-info) 50%, transparent);
}

/* 侧边栏顶部白色 header */
.sidebar-top {
  flex: 0 0 auto;
  padding: 0.75rem 1rem 0.875rem;
  background: var(--md-surface);
  border-bottom: 1px solid var(--md-border);
}

.back-btn {
  display: inline-flex;
  align-items: center;
  gap: 0.375rem;
  padding: 0.25rem 0.375rem;
  font-size: 0.8125rem;
  font-weight: 500;
  color: var(--md-fg-secondary);
  background: transparent;
  border: none;
  border-radius: 8px;
  cursor: pointer;
  line-height: 1;
  transition: all 0.2s ease;
}

.back-btn .chip {
  display: flex;
  align-items: center;
  justify-content: center;
  transition: transform 0.2s ease;
}

.back-btn:hover {
  color: var(--md-info);
  background: var(--md-info-soft);
  transform: translateX(-2px);
}

.back-btn:hover .chip {
  transform: translateX(-1px);
}

.back-btn:focus-visible {
  outline: 2px solid var(--md-info);
  outline-offset: 1px;
}

.back-btn .icon {
  display: block;
  flex: none;
  width: 0.8125rem;
  height: 0.8125rem;
}

.sidebar-top-title {
  display: flex;
  align-items: center;
  gap: 0.625rem;
  margin-top: 0.5rem;
  min-width: 0;
}

.kb-title {
  font-size: 1rem;
  font-weight: 700;
  letter-spacing: 0.01em;
  color: var(--md-fg);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 浅灰内容区 */
.sidebar-body {
  flex: 1 1 auto;
  display: flex;
  flex-direction: column;
  min-height: 0;
}

.section-header {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  gap: 0.5rem;
  padding: 0.875rem 1rem 0.5rem;
}

.section-title {
  position: relative;
  padding-left: 0.5rem;
  font-size: 0.75rem;
  font-weight: 600;
  letter-spacing: 0.02em;
  color: var(--md-fg-muted);
}

.section-title::before {
  content: "";
  position: absolute;
  left: 0;
  top: 50%;
  transform: translateY(-50%);
  width: 3px;
  height: 12px;
  border-radius: 9999px;
  /* 与 Halo 品牌字标一致的蓝色（#0051b0 → #0b87fd） */
  background: linear-gradient(180deg, var(--md-info), var(--md-info-ink));
}

.section-actions {
  display: flex;
  align-items: center;
  gap: 0.125rem;
  margin-left: auto;
}

.icon-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 1.75rem;
  height: 1.75rem;
  color: var(--md-fg-muted);
  background: transparent;
  border: none;
  border-radius: 0.5rem;
  cursor: pointer;
  transition: all 0.2s ease;
}

.icon-btn:hover {
  color: var(--md-info);
  background: var(--md-info-soft);
}

.icon-btn-active {
  color: var(--md-info);
  background: var(--md-info-soft);
}

/* 多选批量操作条 */
.batch-bar {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  gap: 0.5rem;
  margin: 0 1rem 0.5rem;
  padding: 0.375rem 0.5rem;
  background: var(--md-info-soft);
  border: 1px solid var(--md-info-border);
  border-radius: 0.5rem;
}

.batch-all {
  display: inline-flex;
  align-items: center;
  cursor: pointer;
}

.batch-all input {
  width: 0.875rem;
  height: 0.875rem;
  accent-color: var(--md-info);
  cursor: pointer;
}

.batch-info {
  flex: 1 1 auto;
  font-size: 0.75rem;
  color: var(--md-info-ink);
  white-space: nowrap;
}

.batch-actions {
  display: flex;
  align-items: center;
  gap: 0.375rem;
}

.batch-btn {
  height: 1.5rem;
  padding: 0 0.5rem;
  font-size: 0.75rem;
  color: var(--md-fg-secondary);
  background: var(--md-surface);
  border: 1px solid var(--md-border);
  border-radius: 0.375rem;
  cursor: pointer;
  transition: all 0.15s ease;
}

.batch-btn:hover:not(:disabled) {
  color: var(--md-info);
  border-color: var(--md-info);
  background: var(--md-info-soft);
}

.batch-btn.publish {
  color: var(--md-info-fg);
  background: var(--md-info);
  border-color: var(--md-info);
}

.batch-btn.publish:hover:not(:disabled) {
  color: var(--md-info-fg);
  background: var(--md-info-ink);
  border-color: var(--md-info-ink);
}

.batch-btn.danger {
  color: var(--md-danger-ink);
  border-color: var(--md-danger-border);
}

.batch-btn.danger:hover:not(:disabled) {
  color: var(--md-danger-fg);
  background: var(--md-danger);
  border-color: var(--md-danger);
}

.batch-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

/* 搜索框 */
.search-box {
  position: relative;
  flex: 0 0 auto;
  padding: 0 1rem 0.625rem;
}

.search-box input {
  width: 100%;
  height: 2.125rem;
  padding: 0 1.875rem 0 2.125rem;
  font-size: 0.8125rem;
  color: var(--md-fg);
  background: var(--md-surface);
  border: 1px solid var(--md-border);
  border-radius: 0.5rem;
  outline: none;
  transition: all 0.2s ease;
}

.search-box input::placeholder {
  color: var(--md-fg-subtle);
}

.search-box input:focus {
  border-color: var(--md-info);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--md-info) 14%, transparent);
}

.search-icon {
  position: absolute;
  left: 1.4375rem;
  top: 0.625rem;
  width: 0.9375rem;
  height: 0.9375rem;
  color: var(--md-fg-subtle);
  pointer-events: none;
}

.search-clear {
  position: absolute;
  right: 1.25rem;
  top: 0.3125rem;
  display: flex;
  align-items: center;
  justify-content: center;
  width: 1.375rem;
  height: 1.375rem;
  color: var(--md-fg-subtle);
  background: transparent;
  border: none;
  border-radius: 0.25rem;
  cursor: pointer;
}

.search-clear:hover {
  background: var(--md-surface-subtle);
  color: var(--md-fg-secondary);
}

/* 目录树 */
.tree-scroll {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  padding: 0 0.375rem 0.5rem;
}

.tree-scroll::-webkit-scrollbar {
  width: 4px;
}

.tree-scroll::-webkit-scrollbar-thumb {
  background: rgba(100, 116, 139, 0.28);
  border-radius: 9999px;
}

.tree-scroll::-webkit-scrollbar-thumb:hover {
  background: rgba(100, 116, 139, 0.45);
}

.tree-list {
  display: flex;
  flex-direction: column;
  gap: 1px;
  list-style: none;
  margin: 0;
  padding: 0;
}

/* 拖拽激活时容器过渡 */
.tree-scroll {
  transition: background 0.15s ease;
}

/* 拖到顶层（空白区域）提示 */
.tree-scroll.drop-top {
  background: var(--md-primary-soft);
  box-shadow: inset 0 0 0 2px var(--md-info), inset 0 0 0 4px var(--md-surface);
  border-radius: 0.5rem;
}

.tree-node {
  position: relative;
  display: flex;
  align-items: center;
  gap: 0.25rem;
  height: 1.875rem;
  padding: 0 0.5rem;
  border-radius: 0.5rem;
  cursor: pointer;
  transition: background 0.15s ease, box-shadow 0.15s ease, color 0.15s ease;
}

.tree-node::before {
  content: "";
  position: absolute;
  top: 0.375rem;
  bottom: 0.375rem;
  left: 0.125rem;
  width: 3px;
  border-radius: 9999px;
  background: transparent;
  transition: background 0.15s ease;
}

.tree-node:hover {
  background: var(--md-surface-subtle);
  box-shadow: none;
}

.tree-node.selected {
  background: var(--md-info-soft);
  box-shadow: none;
}

.tree-node.selected:hover {
  background: var(--md-info-soft-hover);
}

.tree-node.selected::before {
  background: transparent;
}

/* 层级引导线：每个祖先层级一条竖线，形成连续缩进参考 */
.tree-guide {
  position: absolute;
  top: 0;
  bottom: 0;
  width: 1px;
  background: var(--md-border);
  pointer-events: none;
}

.tree-node.selected .node-title {
  color: var(--md-info-ink);
  font-weight: 500;
}

/* 拖动手柄：网格小圆点 */
/* 拖拽提示：拖动该行时整行变淡即可，不再显示拖动手柄图标 */

/* 被拖拽的源节点 */
.tree-node.dragging-source {
  opacity: 0.45;
  background: var(--md-info-soft);
  cursor: grabbing;
}

/* 有效放置目标（作为其子级） */
.tree-node.drop-target {
  background: var(--md-info-soft);
  box-shadow: inset 0 0 0 1.5px var(--md-info);
}

.tree-node.drop-target::before {
  background: var(--md-info);
}

.tree-node.drop-target .node-title {
  color: var(--md-info-ink);
  font-weight: 500;
}

.tree-node.drop-target .drag-grip {
  opacity: 1;
}

/* 同级排序：在目标上方 / 下方显示插入横线 */
.tree-node.drop-before::after,
.tree-node.drop-after::after {
  content: "";
  position: absolute;
  left: 0.375rem;
  right: 0.375rem;
  height: 0.1875rem;
  border-radius: 9999px;
  background: var(--md-info);
  box-shadow: 0 0 0 1px var(--md-surface);
}

.tree-node.drop-before::after {
  top: 0;
}

.tree-node.drop-after::after {
  bottom: 0;
}

.tree-node.drop-before,
.tree-node.drop-after {
  background: var(--md-info-soft);
}

/* 多选勾选框 */
.multi-check {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 1rem;
  height: 1rem;
  margin-right: 0.125rem;
  color: var(--md-info-fg);
  background: var(--md-surface);
  border: 1px solid var(--md-border);
  border-radius: 0.25rem;
  transition: all 0.15s ease;
}

.multi-check svg {
  width: 0.75rem;
  height: 0.75rem;
}

.multi-check.checked {
  background: var(--md-info);
  border-color: var(--md-info);
  color: var(--md-info-fg);
}

.tree-node.multi-checked {
  background: var(--md-info-soft);
}

.tree-node.multi-checked .node-title {
  color: var(--md-info-ink);
}

.expand-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 1rem;
  height: 1rem;
  flex-shrink: 0;
  color: var(--md-fg-muted);
  background: transparent;
  border: none;
  border-radius: 0.25rem;
  cursor: pointer;
}

.expand-btn:hover {
  color: var(--md-fg);
  background: var(--md-surface-subtle);
}

.node-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 1.375rem;
  height: 1.375rem;
  flex-shrink: 0;
  border-radius: 0.375rem;
}

.node-icon svg {
  width: 0.9375rem;
  height: 0.9375rem;
}

.node-icon.folder {
  color: var(--md-info);
  background: transparent;
}

.node-icon.doc {
  color: var(--md-info);
  background: transparent;
}

.tree-node:hover .node-icon.doc,
.tree-node.selected .node-icon.doc,
.tree-node.selected .node-icon.folder {
  color: var(--md-info);
  background: transparent;
}

.tree-node:hover .node-icon.folder {
  color: var(--md-info);
  background: transparent;
}

.node-title {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 0.8125rem;
  color: var(--md-fg-secondary);
}

.node-actions {
  display: none;
  align-items: center;
  gap: 0.125rem;
  flex-shrink: 0;
}

.tree-node:hover .node-actions {
  display: flex;
}

.action-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 1.375rem;
  height: 1.375rem;
  color: var(--md-fg-muted);
  background: transparent;
  border: none;
  border-radius: 0.25rem;
  cursor: pointer;
  transition: all 0.15s ease;
}

.action-btn:hover {
  color: var(--md-info);
  background: var(--md-info-soft);
}

.action-btn.danger:hover {
  color: var(--md-danger-fg);
  background: var(--md-danger);
}

/* ========== 主内容区 ========== */
.editor-area {
  position: relative;
  z-index: 0;
  flex: 1 1 auto;
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  overflow: hidden;
  background: var(--md-surface);
}

/* ByteMD 全屏：.editor-area 自身形成层叠上下文（z-index:0），
   全屏的 .bytemd 再高的 z-index 也出不去，会被左侧文档树（z-index:1）盖住。
   全屏时把编辑区整体抬到侧栏之上，退出全屏后自动恢复。 */
.kb-detail:has(.bytemd-fullscreen) .editor-area {
  z-index: 10;
}

/* 工具栏行1 */
.doc-toolbar {
  flex: 0 0 auto;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 0.625rem;
  padding: 0.625rem 1.25rem;
  background: var(--md-surface);
  border-bottom: 1px solid var(--md-border);
}

.toolbar-left {
  display: flex;
  align-items: center;
  gap: 0.625rem;
  min-width: 0;
}

.toolbar-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.5rem;
}

/* 操作按钮：统一高度/圆角/低饱和描边，悬停轻微上浮 */
.toolbar-actions .btn {
  height: 32px;
  padding: 0 0.8125rem;
  font-size: 0.8125rem;
  font-weight: 500;
  color: var(--md-fg-secondary);
  background: var(--md-surface);
  border: 1px solid var(--md-border);
  border-radius: 0.5rem;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
  transition: color 0.18s ease, background 0.18s ease, border-color 0.18s ease,
    box-shadow 0.18s ease, transform 0.18s ease;
}

.toolbar-actions .btn:hover:not(:disabled) {
  color: var(--md-fg);
  background: var(--md-surface-subtle);
  border-color: var(--md-border);
  box-shadow: 0 3px 8px rgba(15, 23, 42, 0.08);
  transform: translateY(-1px);
}

.toolbar-actions .btn:active:not(:disabled) {
  transform: translateY(0);
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.06);
}

/* 危险操作：背景与其他按钮保持一致，仅文字/图标用红色提示 */
.toolbar-actions .btn.toolbar-btn-delete {
  color: var(--md-danger-ink);
  background: var(--md-surface);
  border-color: var(--md-border);
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
}

.toolbar-actions .btn.toolbar-btn-delete:hover:not(:disabled) {
  color: var(--md-danger-ink);
  background: var(--md-danger-soft);
  border-color: var(--md-danger-border);
  box-shadow: 0 3px 8px color-mix(in srgb, var(--md-danger) 14%, transparent);
}

/* 彩色图标：按操作类型区分 */
.toolbar-actions .toolbar-btn-save svg {
  color: var(--md-info);
}

.toolbar-actions .toolbar-btn-publish svg {
  color: var(--md-success);
}

.toolbar-actions .toolbar-btn-unpublish svg {
  color: var(--md-warning);
}

.toolbar-actions .toolbar-btn-move svg {
  color: var(--md-info);
}

.toolbar-actions .toolbar-btn-copy svg {
  color: var(--md-purple);
}

.toolbar-actions .toolbar-btn-delete svg {
  color: var(--md-danger);
}

.toolbar-actions .toolbar-btn-settings svg {
  color: var(--md-primary-ink);
}

/* 编辑器区域 */
.editor-wrapper {
  position: relative;
  flex: 1 1 auto;
  display: flex;
  flex-direction: row;
  min-height: 0;
  overflow: hidden;
  padding: 0;
}

.editor-container {
  flex: 1 1 auto;
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  overflow: hidden;
}

/* 预览模式右侧大纲 */
.toc-panel {
  position: relative;
  flex: 0 0 auto;
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: var(--md-surface);
  border-left: 1px solid var(--md-border);
}

/* 拖拽把手：热区保留 8px 便于命中，视觉上只显示 1px 细线（悬停/拖动时出现） */
.toc-resizer {
  position: absolute;
  top: 0;
  bottom: 0;
  left: -4px;
  width: 8px;
  cursor: col-resize;
  z-index: 6;
  background: transparent;
}

.toc-resizer::after {
  content: "";
  position: absolute;
  top: 0;
  bottom: 0;
  left: 4px;
  width: 1px;
  background: transparent;
  transition: background 0.15s ease;
}

.toc-resizer:hover::after,
.toc-resizer:active::after {
  background: color-mix(in srgb, var(--md-info) 50%, transparent);
}

.toc-head {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  gap: 0.375rem;
  padding: 0.75rem 0.875rem 0.5rem;
  font-size: 0.75rem;
  font-weight: 600;
  color: var(--md-fg-muted);
}

.toc-head-title {
  flex: 1 1 auto;
  min-width: 0;
}

.toc-collapse {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 1.375rem;
  height: 1.375rem;
  color: var(--md-fg-muted);
  background: transparent;
  border: none;
  border-radius: 0.25rem;
  cursor: pointer;
  transition: color 0.15s ease, background 0.15s ease;
}

.toc-collapse:hover {
  color: var(--md-fg-secondary);
  background: var(--md-surface-muted);
}

/* 收起后的右侧边条：悬浮在滚动条之上，点击展开大纲 */
.toc-handle {
  position: absolute;
  right: 0;
  top: 50%;
  transform: translateY(-50%);
  z-index: 5;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 0.25rem;
  padding: 0.75rem 0.375rem;
  color: var(--md-fg-muted);
  background: var(--md-surface);
  border: 1px solid var(--md-border);
  border-right: none;
  border-radius: 0.75rem 0 0 0.75rem;
  box-shadow: -2px 0 10px rgba(15, 23, 42, 0.07);
  font-size: 0.75rem;
  cursor: pointer;
  transition: color 0.15s ease, background 0.15s ease;
}

.toc-handle:hover {
  color: var(--md-info-ink);
  background: var(--md-info-soft);
}

.toc-handle-text {
  writing-mode: vertical-rl;
  letter-spacing: 0.15em;
}

.toc-list {
  position: relative;
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  padding: 0 0.5rem 0.75rem;
}

/* 层级竖线：由父级起始，贯穿其全部后代，保证不断开 */
.toc-guide {
  position: absolute;
  width: 1px;
  background: var(--md-border);
  pointer-events: none;
  z-index: 1;
}

.toc-item {
  position: relative;
  display: flex;
  align-items: center;
  gap: 0.25rem;
  /* 固定行高，保证与竖线计算用的 30px 完全一致 */
  height: 30px;
  padding-right: 0.5rem;
  border-radius: 0.375rem;
  font-size: 0.8125rem;
  color: var(--md-fg-secondary);
  cursor: pointer;
  transition: background 0.15s ease, color 0.15s ease;
}

.toc-item:hover {
  background: var(--md-surface-subtle);
}

.toc-item.active {
  color: var(--md-info-ink);
  background: var(--md-info-soft);
  font-weight: 500;
}

.toc-item.active::before {
  content: "";
  position: absolute;
  left: 0.125rem;
  top: 0.5rem;
  bottom: 0.5rem;
  width: 2px;
  border-radius: 9999px;
  background: var(--md-info);
}

.toc-caret,
.toc-caret-placeholder {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 1rem;
  height: 1rem;
}

.toc-caret {
  color: var(--md-fg-muted);
  background: transparent;
  border: none;
  border-radius: 0.25rem;
  cursor: pointer;
}

.toc-caret:hover {
  color: var(--md-fg-secondary);
  background: var(--md-surface-muted);
}

.toc-text {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 底部状态栏 */
.status-bar {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 1rem;
  padding: 0.5rem 1.25rem;
  background: var(--md-surface);
  border-top: 1px solid var(--md-border);
}

.file-path {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 0.75rem;
  color: var(--md-fg-muted);
}

.status-bar-right {
  display: flex;
  align-items: center;
  gap: 1rem;
  flex-shrink: 0;
}

.stat-item {
  font-size: 0.75rem;
  color: var(--md-fg-muted);
  white-space: nowrap;
}

.stat-item.stat-saved {
  color: var(--md-info);
}

.status-btn {
  display: inline-flex;
  align-items: center;
  gap: 0.25rem;
  height: 1.5rem;
  padding: 0 0.625rem 0 0.5rem;
  font-size: 0.75rem;
  font-weight: 500;
  color: var(--md-fg-muted);
  background: var(--md-surface-subtle);
  border: 1px solid var(--md-border);
  border-radius: 999px;
  cursor: pointer;
  transition: color 0.18s ease, background 0.18s ease,
    border-color 0.18s ease, box-shadow 0.18s ease;
}

.status-btn svg {
  transition: transform 0.18s ease;
}

.status-btn:hover {
  color: var(--md-info);
  background: var(--md-info-soft);
  border-color: var(--md-info);
  box-shadow: 0 2px 6px color-mix(in srgb, var(--md-info) 18%, transparent);
}

.status-btn:hover svg {
  transform: translateY(-1px);
}

.status-btn:active {
  transform: translateY(1px);
  box-shadow: none;
}

.view-toggle {
  position: relative;
  display: inline-flex;
  align-items: center;
  box-sizing: border-box;
  height: 34px;
  padding: 3px;
  border-radius: 10px;
  /* 半透明轨道 + 背景模糊，颜色跟随控制台深浅模式 */
  background: color-mix(in srgb, var(--md-surface-muted) 85%, transparent);
  border: 1px solid color-mix(in srgb, var(--md-border) 80%, transparent);
  -webkit-backdrop-filter: blur(14px) saturate(180%);
  backdrop-filter: blur(14px) saturate(180%);
  box-shadow: inset 0 2px 4px color-mix(in srgb, var(--md-fg) 10%, transparent),
    inset 0 -1px 1px color-mix(in srgb, var(--md-surface-elevated) 70%, transparent),
    0 1px 0 color-mix(in srgb, var(--md-surface-elevated) 60%, transparent);
}

/* 选中滑块：纯色磨砂白，无渐变 */
.view-toggle::before {
  content: "";
  position: absolute;
  top: 3px;
  left: 3px;
  box-sizing: border-box;
  width: calc((100% - 6px) / 2);
  height: calc(100% - 6px);
  border-radius: 7px;
  background: color-mix(in srgb, var(--md-surface-elevated) 92%, transparent);
  border: 1px solid color-mix(in srgb, var(--md-border) 60%, transparent);
  -webkit-backdrop-filter: blur(10px) saturate(160%);
  backdrop-filter: blur(10px) saturate(160%);
  box-shadow: 0 3px 6px color-mix(in srgb, var(--md-fg) 18%, transparent),
    0 1px 2px color-mix(in srgb, var(--md-fg) 12%, transparent),
    inset 0 1px 0 var(--md-surface-elevated),
    inset 0 -1px 2px color-mix(in srgb, var(--md-fg) 6%, transparent);
  transition: transform 0.38s cubic-bezier(0.34, 1.2, 0.64, 1);
}

.view-toggle.is-edit::before {
  transform: translateX(100%);
}

.view-toggle button {
  position: relative;
  z-index: 1;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 0.375rem;
  width: 4rem;
  height: 100%;
  padding: 0;
  font-size: 0.8125rem;
  font-weight: 600;
  letter-spacing: 0.02em;
  color: var(--md-fg-muted);
  background: transparent;
  border: none;
  border-radius: 7px;
  cursor: pointer;
  transition: color 0.25s ease;
}

.view-toggle button:hover:not(.active) {
  color: var(--md-fg);
}

.view-toggle button:focus-visible {
  outline: 2px solid color-mix(in srgb, var(--md-info) 55%, transparent);
  outline-offset: 2px;
}

.view-toggle button.active {
  color: var(--md-info-ink);
}

.view-toggle .toggle-icon {
  width: 0.9375rem;
  height: 0.9375rem;
  flex: 0 0 auto;
  transition: transform 0.25s ease;
}

.view-toggle button.active .toggle-icon {
  transform: scale(1.08);
}

.view-toggle button:hover:not(.active) .toggle-icon {
  transform: translateY(-1px);
}

@media (prefers-reduced-motion: reduce) {
  .view-toggle::before,
  .view-toggle button,
  .view-toggle .toggle-icon {
    transition: none;
  }
}

/* ========== 设置抽屉 ========== */
.settings-drawer {
  position: fixed;
  inset: 0;
  z-index: 1000;
}

.drawer-mask {
  position: absolute;
  inset: 0;
  background: rgba(0, 0, 0, 0.35);
}

.drawer-panel {
  position: absolute;
  top: 0;
  right: 0;
  bottom: 0;
  width: 360px;
  max-width: 90vw;
  display: flex;
  flex-direction: column;
  background: var(--md-surface);
  box-shadow: -8px 0 24px rgba(0, 0, 0, 0.12);
}

.drawer-header {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 1rem 1.25rem;
  border-bottom: 1px solid var(--md-border);
}

.drawer-title {
  font-size: 1rem;
  font-weight: 600;
  color: var(--md-fg);
}

.drawer-close {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 2rem;
  height: 2rem;
  color: var(--md-fg-secondary);
  background: transparent;
  border: none;
  border-radius: 0.375rem;
  cursor: pointer;
  transition: all 0.2s ease;
}

.drawer-close:hover {
  color: var(--md-fg);
  background: var(--md-surface-subtle);
}

.drawer-body {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  padding: 1.25rem;
  display: flex;
  flex-direction: column;
  gap: 1.25rem;
}

.form-field {
  display: flex;
  flex-direction: column;
  gap: 0.375rem;
}

.form-field label {
  font-size: 0.8125rem;
  font-weight: 500;
  color: var(--md-fg-secondary);
}

.form-field input {
  width: 100%;
  height: 2.25rem;
  padding: 0 0.75rem;
  font-size: 0.8125rem;
  color: var(--md-fg);
  background: var(--md-surface);
  border: 1px solid var(--md-border);
  border-radius: 0.5rem;
  outline: none;
  transition: all 0.2s ease;
}

.form-field input:focus {
  border-color: var(--md-info);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--md-info) 12%, transparent);
}

.help-text {
  font-size: 0.75rem;
  color: var(--md-fg-subtle);
}

.form-field .error-text {
  color: var(--md-danger-ink);
}

.form-field input.input-error {
  border-color: var(--md-danger);
}

.form-field input.input-error:focus {
  border-color: var(--md-danger);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--md-danger) 12%, transparent);
}

/* 标签输入 */
.tag-input {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.375rem;
  min-height: 2.25rem;
  padding: 0.3125rem 0.5rem;
  background: var(--md-surface);
  border: 1px solid var(--md-border);
  border-radius: 0.5rem;
  cursor: text;
  transition: all 0.2s ease;
}

.tag-input:focus-within {
  border-color: var(--md-info);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--md-info) 12%, transparent);
}

.tag-input input {
  flex: 1 1 auto;
  min-width: 6rem;
  height: 1.5rem;
  padding: 0;
  font-size: 0.8125rem;
  border: none;
  box-shadow: none;
}

.tag-input input:focus {
  border: none;
  box-shadow: none;
}

.tag-chip {
  display: inline-flex;
  align-items: center;
  gap: 0.25rem;
  padding: 0.125rem 0.375rem 0.125rem 0.5rem;
  font-size: 0.75rem;
  color: var(--md-fg-secondary);
  background: var(--md-surface-subtle);
  border: 1px solid var(--md-border);
  border-radius: 0.375rem;
}

.tag-remove {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 1rem;
  height: 1rem;
  color: var(--md-fg-muted);
  background: transparent;
  border: none;
  border-radius: 0.25rem;
  cursor: pointer;
}

.tag-remove:hover {
  color: var(--md-danger);
  background: var(--md-danger-soft);
}

/* 提示卡片 */
.tip-card {
  display: flex;
  align-items: flex-start;
  gap: 0.5rem;
  padding: 0.75rem;
  background: var(--md-info-soft);
  border: 1px solid var(--md-info-border);
  border-radius: 0.5rem;
}

.tip-card .tip-icon {
  flex-shrink: 0;
  width: 1rem;
  height: 1rem;
  color: var(--md-info);
  margin-top: 0.125rem;
}

.tip-card p {
  font-size: 0.75rem;
  line-height: 1.5;
  color: var(--md-info-ink);
  margin: 0;
}

/* 移动文档弹窗 */
.move-modal-body {
  display: flex;
  flex-direction: column;
  gap: 0.25rem;
  max-height: 60vh;
  overflow-y: auto;
  padding: 0.25rem 0;
}

.move-modal-tip {
  font-size: 0.8125rem;
  color: var(--md-fg-muted);
  margin: 0 0 0.5rem;
}

.move-option {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  padding: 0.5rem 0.625rem;
  border-radius: 0.5rem;
  cursor: pointer;
  transition: background 0.15s ease;
}

.move-option:hover {
  background: var(--md-surface-subtle);
}

.move-option.selected {
  background: var(--md-info-soft);
}

.move-option input[type="radio"] {
  accent-color: var(--md-info);
  margin: 0;
  flex-shrink: 0;
}

.move-option-icon {
  width: 1rem;
  height: 1rem;
  flex-shrink: 0;
  color: var(--md-fg-muted);
}

.move-option.selected .move-option-icon {
  color: var(--md-info);
}

.move-option span {
  font-size: 0.8125rem;
  color: var(--md-fg-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.move-option.selected span {
  color: var(--md-info-ink);
  font-weight: 500;
}

.drawer-footer {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 0.5rem;
  padding: 1rem 1.25rem;
  border-top: 1px solid var(--md-border);
  background: var(--md-surface-subtle);
}

/* 抽屉动画 */
.drawer-enter-active,
.drawer-leave-active {
  transition: opacity 0.25s ease;
}

.drawer-enter-active .drawer-panel,
.drawer-leave-active .drawer-panel {
  transition: transform 0.25s ease;
}

.drawer-enter-from,
.drawer-leave-to {
  opacity: 0;
}

.drawer-enter-from .drawer-panel,
.drawer-leave-to .drawer-panel {
  transform: translateX(100%);
}

/* ========== 按钮美化（绿色主题） ========== */
:deep(.btn) {
  border-radius: 0.5rem;
  font-weight: 500;
  transition: all 0.2s ease;
}

:deep(.btn-default) {
  background: var(--md-surface);
  border: 1px solid var(--md-border);
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.04);
}

:deep(.btn-default:hover) {
  background-color: var(--md-surface-muted);
  border-color: var(--md-border-strong);
  color: var(--md-fg);
  box-shadow: 0 2px 6px rgba(0, 0, 0, 0.06);
}

:deep(.btn-default .btn-icon) {
  color: var(--md-fg-muted);
  transition: color 0.2s ease;
}

:deep(.btn-default:hover .btn-icon) {
  color: var(--md-fg);
}

:deep(.btn-danger) {
  color: var(--md-danger-fg);
  border: 1px solid var(--md-danger);
  background: var(--md-danger);
}

:deep(.btn-danger:hover) {
  background: color-mix(in srgb, var(--md-danger) 86%, var(--md-fg));
  border-color: color-mix(in srgb, var(--md-danger) 86%, var(--md-fg));
  color: var(--md-danger-fg);
  box-shadow: 0 2px 10px color-mix(in srgb, var(--md-danger) 32%, transparent);
}

:deep(.btn-danger .btn-icon) {
  color: var(--md-danger-fg);
}

:deep(.btn-secondary) {
  background: var(--md-surface-muted);
  border-color: var(--md-border-strong);
  color: var(--md-fg-secondary);
}

:deep(.btn-secondary:hover) {
  background: var(--md-border);
  border-color: var(--md-border-strong);
}

/* 隐藏的原生文件输入 */
.hidden-input {
  display: none;
}

/* 设置抽屉：封面 */
.cover-field {
  display: flex;
  gap: 0.75rem;
  align-items: flex-start;
}

.cover-preview {
  width: 7rem;
  height: 4rem;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: 0.5rem;
  border: 1px solid var(--md-border);
  background: var(--md-surface-subtle);
  overflow: hidden;
}

.cover-preview img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.cover-placeholder {
  font-size: 0.75rem;
  color: var(--md-fg-subtle);
}

.cover-actions {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 0.375rem;
}

.cover-remove {
  padding: 0;
  font-size: 0.75rem;
  color: var(--md-danger);
  background: transparent;
  border: none;
  cursor: pointer;
}

.cover-remove:hover {
  text-decoration: underline;
}

.form-field textarea {
  width: 100%;
  padding: 0.5rem 0.75rem;
  font-size: 0.8125rem;
  line-height: 1.5;
  color: var(--md-fg);
  background: var(--md-surface);
  border: 1px solid var(--md-border);
  border-radius: 0.5rem;
  outline: none;
  resize: vertical;
  transition: all 0.2s ease;
}

.form-field textarea:focus {
  border-color: var(--md-info);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--md-info) 12%, transparent);
}

/* 批量导入 */
.import-modal-body {
  display: flex;
  flex-direction: column;
  gap: 1rem;
}

.import-modal-tip {
  font-size: 0.8125rem;
  color: var(--md-fg-muted);
  margin: 0;
}

.import-parent-list {
  display: flex;
  flex-direction: column;
  gap: 0.25rem;
  max-height: 12rem;
  overflow-y: auto;
  padding: 0.25rem 0;
  border: 1px solid var(--md-border);
  border-radius: 0.5rem;
}

.import-files-area {
  display: flex;
  flex-direction: column;
  gap: 0.625rem;
}

.import-pick-btn {
  display: inline-flex;
  align-items: center;
  gap: 0.375rem;
  padding: 0.5rem 0.875rem;
  font-size: 0.8125rem;
  font-weight: 500;
  color: var(--md-info-ink);
  background: var(--md-info-soft);
  border: 1px solid var(--md-info-border);
  border-radius: 0.5rem;
  cursor: pointer;
  transition: all 0.2s ease;
}

.import-pick-btn:hover {
  background: var(--md-info-soft-hover);
}

.import-tip {
  font-size: 0.75rem;
  color: var(--md-fg-subtle);
  margin: 0;
}

.import-file-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 0.375rem;
  max-height: 10rem;
  overflow-y: auto;
}

.import-file-item {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  padding: 0.375rem 0.5rem;
  background: var(--md-surface-subtle);
  border: 1px solid var(--md-border);
  border-radius: 0.5rem;
}

.import-file-item svg {
  flex-shrink: 0;
  color: var(--md-info);
}

.import-file-name {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 0.8125rem;
  color: var(--md-fg-secondary);
}

.import-file-remove {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 1.25rem;
  height: 1.25rem;
  flex-shrink: 0;
  color: var(--md-fg-muted);
  background: transparent;
  border: none;
  border-radius: 0.25rem;
  cursor: pointer;
}

.import-file-remove:hover {
  color: var(--md-danger);
  background: var(--md-danger-soft);
}

.import-empty {
  font-size: 0.8125rem;
  color: var(--md-fg-subtle);
  margin: 0;
  padding: 0.375rem 0;
}

/* ========== 移动端适配（≤767px） ========== */
/* 移动端顶部栏：默认隐藏，移动端显示 */
.mobile-topbar {
  display: none;
}

@media (max-width: 767px) {
  .kb-detail {
    height: 100vh;
    height: 100dvh;
  }

  /* 顶部栏：返回 + 标题 + 目录 */
  .mobile-topbar {
    flex: 0 0 auto;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    height: 3rem;
    padding: 0 0.75rem;
    background: var(--md-surface);
    border-bottom: 1px solid var(--md-border);
    z-index: 10;
  }

  .mobile-topbar-btn {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 2.25rem;
    height: 2.25rem;
    color: var(--md-fg-secondary);
    background: transparent;
    border: none;
    border-radius: 0.5rem;
    cursor: pointer;
    transition: all 0.2s ease;
  }

  .mobile-topbar-btn:hover {
    color: var(--md-fg);
    background: var(--md-surface-subtle);
  }

  .mobile-topbar-title {
    flex: 1 1 auto;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    font-size: 1rem;
    font-weight: 600;
    color: var(--md-fg);
    text-align: center;
  }

  .main-layout {
    position: relative;
  }

  /* 侧边栏：转为左侧抽屉 */
  .sidebar {
    position: fixed;
    top: 0;
    bottom: 0;
    left: 0;
    width: min(86vw, 320px) !important;
    z-index: 1200;
    transform: translateX(-105%);
    transition: transform 0.25s ease;
    box-shadow: 4px 0 24px rgba(0, 0, 0, 0.18);
    border-right: none;
  }

  .sidebar.mobile-open {
    transform: translateX(0);
  }

  .resize-handle {
    display: none;
  }

  .mobile-drawer-mask {
    position: fixed;
    inset: 0;
    z-index: 1190;
    background: rgba(0, 0, 0, 0.4);
  }

  /* 工具栏：切换项固定，操作按钮横向滚动 */
  .doc-toolbar {
    flex-wrap: nowrap;
    padding: 0.5rem 0.75rem;
    gap: 0.5rem;
  }

  .toolbar-left {
    flex-shrink: 0;
  }

  .toolbar-actions {
    flex-wrap: nowrap;
    overflow-x: auto;
    -webkit-overflow-scrolling: touch;
    scrollbar-width: none;
    min-width: 0;
    padding-bottom: 0.125rem;
  }

  .toolbar-actions::-webkit-scrollbar {
    display: none;
  }

  .toolbar-actions .btn {
    flex-shrink: 0;
  }

  /* 状态栏：仅保留字数/行数/回到顶部 */
  .status-bar {
    padding: 0.5rem 0.75rem;
    gap: 0.75rem;
  }

  .status-bar-right {
    gap: 0.75rem;
  }

  .stat-item.hide-mobile {
    display: none;
  }

  /* 编辑器区域 */
  .editor-wrapper {
    padding: 0;
  }

  .editor-container {
    min-height: 0;
  }

  /* 弹窗宽度适配 */
  :deep(.modal-content) {
    width: calc(100vw - 1.5rem) !important;
    max-height: 85vh;
  }

  /* 设置抽屉占满宽度 */
  .drawer-panel {
    width: 100vw;
    max-width: 100vw;
  }
}

/* 桌面端：移动端顶部栏保持隐藏 */
@media (min-width: 768px) {
  .mobile-topbar {
    display: none !important;
  }

  .mobile-drawer-mask {
    display: none !important;
  }
}
/* 窄屏隐藏右侧大纲，避免挤压正文 */
@media (max-width: 1100px) {
  .toc-panel,
  .toc-handle {
    display: none !important;
  }
}
</style>

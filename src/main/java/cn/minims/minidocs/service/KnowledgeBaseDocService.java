package cn.minims.minidocs.service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import tools.jackson.databind.JsonNode;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.MetadataUtil;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;
import run.halo.app.plugin.ReactiveSettingFetcher;
import cn.minims.minidocs.extension.KnowledgeBase;
import cn.minims.minidocs.extension.KnowledgeBaseDoc;
import cn.minims.minidocs.setting.BasicSetting;

import static org.springframework.data.domain.Sort.Order;
import static run.halo.app.extension.index.query.Queries.and;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

/**
 * 知识库文档业务服务：CRUD、文档树、slug、发布流程、移动、导出。
 *
 * @author Cosolar
 */
@Service
@RequiredArgsConstructor
public class KnowledgeBaseDocService {

    public static final String PHASE_DRAFT = "draft";
    public static final String PHASE_PUBLISHED = "published";

    /** 批量发布时并发更新文档的数量：兼顾吞吐与 Halo 存储写压力。 */
    private static final int BATCH_PUBLISH_CONCURRENCY = 4;

    private final ReactiveExtensionClient client;
    private final KnowledgeBaseService knowledgeBaseService;
    private final ReactiveSettingFetcher settingFetcher;

    /**
     * 分页查询知识库下的文档，支持 phase 与标题关键字过滤。
     */
    public Mono<ListResult<KnowledgeBaseDoc>> list(String kbName, String keyword, String phase,
        int page, int size) {
        var builder = ListOptions.builder();
        builder.fieldQuery(equal("spec.knowledgeBaseName", kbName));
        if (StringUtils.hasText(phase)) {
            builder.andQuery(equal("spec.phase", phase));
        }
        if (StringUtils.hasText(keyword)) {
            builder.andQuery(contains("spec.title", keyword));
        }
        var sort = Sort.by(Order.asc("spec.priority"), Order.asc("metadata.name"));
        return client.listBy(KnowledgeBaseDoc.class, builder.build(),
            PageRequestImpl.of(page, size, sort));
    }

    /**
     * 列出知识库下全部文档（供文档树构建）。
     */
    public Flux<KnowledgeBaseDoc> listAll(String kbName, String phase) {
        var builder = ListOptions.builder();
        builder.fieldQuery(equal("spec.knowledgeBaseName", kbName));
        if (StringUtils.hasText(phase)) {
            builder.andQuery(equal("spec.phase", phase));
        }
        return client.listAll(KnowledgeBaseDoc.class, builder.build(),
            Sort.by(Order.asc("spec.priority"), Order.asc("metadata.name")));
    }

    /**
     * 获取文档，并校验其属于指定知识库。
     */
    public Mono<KnowledgeBaseDoc> get(String kbName, String docName) {
        return client.fetch(KnowledgeBaseDoc.class, docName)
            .filter(doc -> kbName.equals(doc.getSpec().getKnowledgeBaseName()))
            .switchIfEmpty(Mono.error(
                new ResponseStatusException(HttpStatus.NOT_FOUND, "文档不存在: " + docName)));
    }

    /**
     * 创建文档：自动填充知识库名、slug（唯一）、作者（当前用户）与更新时间。
     */
    public Mono<KnowledgeBaseDoc> create(String kbName, KnowledgeBaseDoc doc) {
        return create(kbName, doc, null);
    }

    /**
     * 创建文档，可指定作者（通常为当前登录用户）；作者为空时回退到 "unknown"。
     */
    public Mono<KnowledgeBaseDoc> create(String kbName, KnowledgeBaseDoc doc, String author) {
        return knowledgeBaseService.get(kbName)
            .flatMap(kb -> {
                var spec = doc.getSpec();
                if (spec == null || !StringUtils.hasText(spec.getTitle())) {
                    return Mono.error(
                        new ResponseStatusException(HttpStatus.BAD_REQUEST, "文档标题不能为空"));
                }
                spec.setKnowledgeBaseName(kbName);
                if (!StringUtils.hasText(spec.getPhase())) {
                    spec.setPhase(PHASE_DRAFT);
                }
                // 创建文档时默认写入创建时间与更新时间
                var now = Instant.now();
                if (spec.getCreationTime() == null) {
                    spec.setCreationTime(now);
                }
                spec.setUpdateTime(now);
                var authorMono = StringUtils.hasText(spec.getAuthor())
                    ? Mono.just(spec.getAuthor())
                    : Mono.justOrEmpty(author).defaultIfEmpty("unknown");
                return authorMono.flatMap(name -> {
                    spec.setAuthor(name);
                    return uniqueSlug(kbName, spec.getSlug(), spec.getTitle(), 0);
                }).flatMap(slug -> {
                    spec.setSlug(slug);
                    doc.setSpec(spec);
                    MetadataUtil.nullSafeLabels(doc)
                        .put(KnowledgeBaseService.KNOWLEDGE_BASE_LABEL, kbName);
                    return client.create(doc)
                        .flatMap(created -> knowledgeBaseService.touch(kbName)
                            .thenReturn(created));
                });
            });
    }

    /**
     * 更新文档（整体替换 spec）：刷新更新时间；状态变为 published 且无发布时间时自动补写。
     */
    public Mono<KnowledgeBaseDoc> update(String kbName, String docName, KnowledgeBaseDoc update) {
        return get(kbName, docName).flatMap(existing -> {
            var spec = update.getSpec();
            if (spec == null || !StringUtils.hasText(spec.getTitle())) {
                return Mono.error(
                    new ResponseStatusException(HttpStatus.BAD_REQUEST, "文档标题不能为空"));
            }
            // 创建人（author）与创建时间由系统维护：更新时若未显式提供则保留原有值，避免被清空
            if (!StringUtils.hasText(spec.getAuthor())) {
                spec.setAuthor(existing.getSpec().getAuthor());
            }
            spec.setCreationTime(existing.getSpec().getCreationTime());
            // slug 在知识库内唯一：仅当显式修改 slug 时校验冲突（排除自身），
            // 未修改或清空时不校验，避免误伤仅保存正文/设置等场景
            var existingSlug = existing.getSpec().getSlug();
            Mono<Void> slugCheck = !StringUtils.hasText(spec.getSlug())
                || Objects.equals(spec.getSlug(), existingSlug)
                ? Mono.empty()
                : checkSlugAvailable(kbName, spec.getSlug()).then();
            return slugCheck.then(Mono.defer(() -> {
                existing.setSpec(spec);
                spec.setUpdateTime(Instant.now());
                if (PHASE_PUBLISHED.equals(spec.getPhase())
                    && spec.getPublishTime() == null) {
                    spec.setPublishTime(Instant.now());
                }
                return client.update(existing)
                    .flatMap(updated -> knowledgeBaseService.touch(kbName).thenReturn(updated));
            }));
        });
    }

    /**
     * 校验 slug 在知识库内未被其它文档占用，冲突时返回 400。
     */
    private Mono<String> checkSlugAvailable(String kbName, String slug) {
        return client.listBy(KnowledgeBaseDoc.class,
                ListOptions.builder().fieldQuery(and(
                    equal("spec.knowledgeBaseName", kbName),
                    equal("spec.slug", slug))).build(),
                PageRequestImpl.of(1, 1))
            .flatMap(result -> result.getItems().isEmpty()
                ? Mono.just(slug)
                : Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "文档别名已存在: " + slug)));
    }

    /**
     * 发布知识库下的全部文档：统一置为已发布并刷新发布时间。
     *
     * <p>阅读页由前端实时渲染 Markdown，发布不再需要生成 HTML；并发处理各项，
     * 单项失败不影响其余项，结束时只刷新一次知识库更新时间。
     */
    public Mono<BatchPublishResult> publishAll(String kbName) {
        var now = Instant.now();
        return listAll(kbName, null)
            .flatMap(doc -> publishDoc(doc, now)
                    .thenReturn("")
                    .onErrorResume(e -> Mono.just(
                        doc.getSpec().getTitle() + ": " + e.getMessage())),
                BATCH_PUBLISH_CONCURRENCY)
            .collectList()
            .flatMap(messages -> {
                var failed = messages.stream()
                    .filter(m -> m != null && !m.isEmpty())
                    .toList();
                return knowledgeBaseService.touch(kbName)
                    .thenReturn(new BatchPublishResult(messages.size() - failed.size(), failed));
            });
    }

    private Mono<Void> publishDoc(KnowledgeBaseDoc doc, Instant now) {
        var spec = doc.getSpec();
        spec.setPhase(PHASE_PUBLISHED);
        spec.setPublishTime(now);
        spec.setUpdateTime(now);
        return client.update(doc)
            .retryWhen(Retry.max(2))
            .then();
    }

    /**
     * 批量发布结果：成功数量与失败明细（{@code 文档名: 失败原因}）。
     */
    public record BatchPublishResult(int updated, List<String> failed) {
    }

    /**
     * 发布文档：phase 置为 published 并刷新 publishTime 与 updateTime。
     */
    public Mono<Void> publish(String kbName, String docName) {
        return get(kbName, docName).flatMap(doc -> {
            doc.getSpec().setPhase(PHASE_PUBLISHED);
            doc.getSpec().setPublishTime(Instant.now());
            doc.getSpec().setUpdateTime(Instant.now());
            return client.update(doc)
                .then(knowledgeBaseService.touch(kbName));
        });
    }

    /**
     * 取消发布：将已发布文档置回草稿状态，并清除发布时间，刷新所属知识库统计。
     */
    public Mono<Void> unpublish(String kbName, String docName) {
        return get(kbName, docName).flatMap(doc -> {
            doc.getSpec().setPhase(PHASE_DRAFT);
            doc.getSpec().setPublishTime(null);
            doc.getSpec().setUpdateTime(Instant.now());
            return client.update(doc)
                .then(knowledgeBaseService.touch(kbName));
        });
    }

    /**
     * 删除文档（级联删除其子树），并刷新所属知识库统计（含“最近更新”时间）。
     */
    public Mono<Void> delete(String kbName, String docName) {
        return get(kbName, docName)
            .flatMap(doc -> deleteRecursively(docName)
                // 等待根文档从索引中移除，保证删除返回后目录树查询不再返回该节点
                .then(awaitIndexRemoved(docName))
                .then(knowledgeBaseService.refreshStats(kbName)));
    }

    /**
     * 轮询等待索引删除完成。Halo 的扩展删除通过异步 store-watcher 同步索引，删除返回后立即
     * 用 listAll 查询可能仍读到旧数据；此方法带超时与容错，索引未及时删除也不阻塞主流程。
     */
    private Mono<Void> awaitIndexRemoved(String name) {
        return Mono.defer(() -> client.fetch(KnowledgeBaseDoc.class, name)
                .switchIfEmpty(Mono.empty())
                .flatMap(doc -> Mono.delay(Duration.ofMillis(120))
                    .then(awaitIndexRemoved(name))))
            .timeout(Duration.ofSeconds(5))
            .onErrorResume(e -> Mono.empty());
    }

    private Mono<Void> deleteRecursively(String docName) {
        return client.fetch(KnowledgeBaseDoc.class, docName)
            .flatMap(doc -> client.listAll(KnowledgeBaseDoc.class,
                    ListOptions.builder()
                        .fieldQuery(equal("spec.parentName", docName))
                        .build(),
                    Sort.unsorted())
                .flatMap(child -> deleteRecursively(child.getMetadata().getName()))
                .then(client.delete(doc).then()));
    }

    /**
     * 移动文档：修改 parentName 与 priority，并阻止移动到自身或其子文档下。
     *
     * <p>当仅传 parentName / priority 时保持原有行为（简单移动）；当传 beforeName 或
     * afterName 时，在目标节点的同级中执行排序（插入到其之前或之后），并重排同组兄弟节点的
     * priority 为连续整数，保证顺序与显示一致。
     */
    public Mono<Void> move(String kbName, String docName, String parentName, Integer priority,
        String beforeName, String afterName) {
        return get(kbName, docName)
            .flatMap(moved -> wouldCreateCycle(docName, parentName)
                .flatMap(cycle -> {
                    if (cycle) {
                        return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "不能移动到自身或其子文档下"));
                    }
                    String parent = StringUtils.hasText(parentName) ? parentName : null;
                    moved.getSpec().setParentName(parent);
                    // 同级排序：插入到目标之前/之后，并重排兄弟节点
                    if (StringUtils.hasText(beforeName) || StringUtils.hasText(afterName)) {
                        return reorderSiblings(kbName, parent, beforeName, afterName, docName,
                            moved)
                            .then(client.update(moved)
                                .then(knowledgeBaseService.touch(kbName)));
                    }
                    if (priority != null) {
                        moved.getSpec().setPriority(priority);
                    }
                    return client.update(moved)
                        .then(knowledgeBaseService.touch(kbName));
                }));
    }

    /**
     * 将 moved 节点插入到目标节点（target = beforeName 或 afterName）之前/之后，
     * 并把目标父级下的整组兄弟节点 priority 重排为 0..n-1。
     */
    private Mono<Void> reorderSiblings(String kbName, String parentName, String beforeName,
        String afterName, String docName, KnowledgeBaseDoc moved) {
        String targetName = StringUtils.hasText(beforeName) ? beforeName : afterName;
        boolean isAfter = !StringUtils.hasText(beforeName);
        String parent = StringUtils.hasText(parentName) ? parentName : null;
        return client.listAll(KnowledgeBaseDoc.class,
                ListOptions.builder()
                    .fieldQuery(equal("spec.knowledgeBaseName", kbName))
                    .build(),
                Sort.by(Order.asc("spec.priority"), Order.asc("metadata.name")))
            .collectList()
            .flatMap(all -> {
                List<KnowledgeBaseDoc> docs = all.stream()
                    .filter(d -> Objects.equals(d.getSpec().getParentName(), parent))
                    .collect(Collectors.toCollection(ArrayList::new));
                docs.removeIf(d -> d.getMetadata().getName().equals(docName));
                int idx;
                if (!StringUtils.hasText(targetName)) {
                    idx = isAfter ? docs.size() : 0;
                } else {
                    idx = indexOfDoc(docs, targetName);
                    if (idx < 0) {
                        idx = isAfter ? docs.size() : 0;
                    } else if (isAfter) {
                        idx += 1;
                    }
                }
                docs.add(idx, moved);
                Mono<Void> chain = Mono.empty();
                for (int i = 0; i < docs.size(); i++) {
                    KnowledgeBaseDoc d = docs.get(i);
                    if (d.getMetadata().getName().equals(docName)) {
                        moved.getSpec().setPriority(i);
                        continue;
                    }
                    if (!Objects.equals(d.getSpec().getPriority(), i)) {
                        d.getSpec().setPriority(i);
                        chain = chain.then(client.update(d).then());
                    }
                }
                return chain;
            });
    }

    private int indexOfDoc(List<KnowledgeBaseDoc> docs, String name) {
        for (int i = 0; i < docs.size(); i++) {
            if (docs.get(i).getMetadata().getName().equals(name)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 构建文档树。phase 为空表示包含全部状态（管理端）；传 published 表示仅已发布（公开端）。
     */
    public Mono<List<DocTreeNode>> buildTree(String kbName, String phase) {
        return listAll(kbName, phase).collectList().map(docs -> {
            Map<String, List<DocTreeNode>> byParent = docs.stream()
                .map(DocTreeNode::from)
                .collect(Collectors.groupingBy(
                    node -> node.getParentName() == null ? "" : node.getParentName(),
                    LinkedHashMap::new, Collectors.toList()));
            byParent.values().forEach(nodes -> nodes.sort(Comparator
                .comparing(DocTreeNode::getPriority, Comparator.nullsLast(Integer::compareTo))
                .thenComparing(DocTreeNode::getName)));
            return byParent.getOrDefault("", List.of()).stream()
                .map(node -> attachChildren(node, byParent))
                .toList();
        });
    }

    private DocTreeNode attachChildren(DocTreeNode node,
        Map<String, List<DocTreeNode>> byParent) {
        var children = new ArrayList<>(byParent.getOrDefault(node.getName(), List.of()));
        children.forEach(child -> attachChildren(child, byParent));
        node.setChildren(children);
        return node;
    }

    /**
     * 获取已发布文档（公开接口使用）。
     */
    public Mono<KnowledgeBaseDoc> getPublishedDoc(String kbName, String docName) {
        return get(kbName, docName)
            .filter(doc -> PHASE_PUBLISHED.equals(doc.getSpec().getPhase()));
    }

    /**
     * 按 slug 查询已发布文档（公开接口使用）。
     *
     * <p>文档树输出的 {@code data-slug} 在文档未配置 slug 时会回退成
     * {@code metadata.name}，因此这里额外按 name 兜底，保证阅读页 / 分享页
     * 无刷新切换文档时不会因标识形式不同而返回 404。仍严格限制为已发布文档。
     */
    public Mono<KnowledgeBaseDoc> getPublishedDocBySlug(String slug) {
        return listPublishedBySlug(slug)
            .next()
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文档不存在: " + slug)));
    }

    /**
     * 按 slug 查询所有已发布文档（跨知识库全局查询，按元数据名称稳定排序）。
     *
     * <p>slug 仅在单个知识库内唯一，跨库重名时可能命中多条，调用方需结合访问权限
     * 逐条判定，不能只取第一条。slug 未命中时按 metadata.name 兜底（文档树输出的
     * {@code data-slug} 在未配置 slug 时会回退成 metadata.name）。
     */
    public Flux<KnowledgeBaseDoc> listPublishedBySlug(String slug) {
        Flux<KnowledgeBaseDoc> bySlug = client.listAll(KnowledgeBaseDoc.class,
            ListOptions.builder().fieldQuery(and(
                equal("spec.slug", slug),
                equal("spec.phase", PHASE_PUBLISHED))).build(),
            Sort.by(Order.asc("metadata.name")));
        Mono<KnowledgeBaseDoc> byName = client.fetch(KnowledgeBaseDoc.class, slug)
            .filter(doc -> PHASE_PUBLISHED.equals(doc.getSpec().getPhase()))
            .onErrorResume(e -> Mono.empty());
        return bySlug.switchIfEmpty(byName.flux());
    }

    /**
     * 按所属知识库与 slug 查询已发布文档（公开接口使用）。
     *
     * <p>slug 仅在单个知识库内唯一，查询必须带上知识库条件，不能先全局取一条再按
     * 知识库过滤——否则其他知识库存在同 slug 文档时会误命中并被过滤成 404。
     * 与 {@link #getPublishedDocBySlug(String)} 一致，slug 未命中时按 metadata.name 兜底。
     */
    public Mono<KnowledgeBaseDoc> getPublishedDocBySlug(String kbName, String docSlug) {
        Mono<KnowledgeBaseDoc> bySlug = client.listBy(KnowledgeBaseDoc.class,
                ListOptions.builder().fieldQuery(and(
                    equal("spec.knowledgeBaseName", kbName),
                    equal("spec.slug", docSlug),
                    equal("spec.phase", PHASE_PUBLISHED))).build(),
                PageRequestImpl.of(1, 1))
            .flatMap(result -> result.getItems().stream().findFirst()
                .map(Mono::just)
                .orElseGet(Mono::empty));
        Mono<KnowledgeBaseDoc> byName = client.fetch(KnowledgeBaseDoc.class, docSlug)
            .filter(doc -> Objects.equals(kbName, doc.getSpec().getKnowledgeBaseName())
                && PHASE_PUBLISHED.equals(doc.getSpec().getPhase()))
            .onErrorResume(e -> Mono.empty());
        return bySlug
            .switchIfEmpty(byName)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "文档不存在: " + docSlug)));
    }

    /**
     * 按名称或 slug 获取知识库内文档（含草稿等任意阶段）。
     * <p>供已通过资源级权限校验的登录用户读取其有权限访问的（私有）知识库文档：
     * 先按 {@code metadata.name} 精确命中并校验归属，未命中再退回按 {@code spec.slug}
     * 在该知识库内查询；两者均无则返回 404。</p>
     */
    public Mono<KnowledgeBaseDoc> getByNameOrSlug(String kbName, String key) {
        return client.fetch(KnowledgeBaseDoc.class, key)
            .filter(doc -> Objects.equals(kbName, doc.getSpec().getKnowledgeBaseName()))
            .switchIfEmpty(findInKbBySlug(kbName, key));
    }

    private Mono<KnowledgeBaseDoc> findInKbBySlug(String kbName, String slug) {
        return client.listBy(KnowledgeBaseDoc.class,
                ListOptions.builder().fieldQuery(and(
                    equal("spec.slug", slug),
                    equal("spec.knowledgeBaseName", kbName))).build(),
                PageRequestImpl.of(1, 1))
            .flatMap(result -> result.getItems().stream().findFirst()
                .map(Mono::just)
                .orElseGet(() -> Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "文档不存在: " + slug))));
    }

    /**
     * 全局按名称或 slug 列出候选文档（含草稿等任意阶段），供全局读取接口按权限筛选。
     * <p>先按 {@code metadata.name} 精确定位（全局唯一，命中即止）；未命中再按
     * {@code spec.slug} 跨知识库查询并返回全部候选，避免多个知识库存在同 slug 文档时
     * 只随机取到一条，导致权限过滤后误判 404 或返回错误文档。
     * 文档所属知识库的可见性由调用方逐条校验。</p>
     */
    public Flux<KnowledgeBaseDoc> listByNameOrSlugGlobal(String key) {
        return client.fetch(KnowledgeBaseDoc.class, key)
            .flux()
            .switchIfEmpty(client.listAll(KnowledgeBaseDoc.class,
                ListOptions.builder().fieldQuery(equal("spec.slug", key)).build(),
                Sort.by(Order.asc("metadata.name"))));
    }

    /**
     * 导出文档 Markdown，受 allowDocExport 设置约束。
     */
    public Mono<String> exportMarkdown(String kbName, String docName) {
        return settingFetcher.fetch("basic", BasicSetting.class)
            .map(BasicSetting::docExportEnabled)
            .defaultIfEmpty(true)
            .flatMap(enabled -> {
                if (!enabled) {
                    return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "文档导出已被管理员禁用"));
                }
                return get(kbName, docName)
                    .map(doc -> doc.getSpec().getRaw() == null ? ""
                        : doc.getSpec().getRaw());
            });
    }

    private Mono<Boolean> wouldCreateCycle(String docName, String parentName) {
        if (!StringUtils.hasText(parentName)) {
            return Mono.just(false);
        }
        if (docName.equals(parentName)) {
            return Mono.just(true);
        }
        return client.fetch(KnowledgeBaseDoc.class, parentName)
            .flatMap(parent -> wouldCreateCycle(docName, parent.getSpec().getParentName()))
            .defaultIfEmpty(true);
    }

    /**
     * 生成知识库内唯一的 slug：优先使用传入 slug；留空时按
     * {@code DOC + yyyyMMddHHmmss + 6位随机数} 自动生成，冲突时追加随机后缀。
     */
    private Mono<String> uniqueSlug(String kbName, String slug, String title, int attempt) {
        var base = StringUtils.hasText(slug) ? slug : autoSlug();
        var candidate = attempt == 0 ? base : base + "-" + randomSuffix();
        return client.listBy(KnowledgeBaseDoc.class,
                ListOptions.builder().fieldQuery(and(
                    equal("spec.knowledgeBaseName", kbName),
                    equal("spec.slug", candidate))).build(),
                PageRequestImpl.of(1, 1))
            .flatMap(result -> result.getItems().isEmpty()
                ? Mono.just(candidate)
                : uniqueSlug(kbName, base, title, attempt + 1));
    }

    private String autoSlug() {
        var ts = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
            .format(LocalDateTime.now());
        return "DOC" + ts + randomSuffix();
    }

    private String randomSuffix() {
        return String.format("%06d", ThreadLocalRandom.current().nextInt(1_000_000));
    }

    // ==================== 知识库导入 / 导出 ====================

    /**
     * 将若干知识库打包导出为 zip 字节流。
     * <p>每个知识库一个顶层文件夹，内含 config.json（描述层级与元数据）与 docs/*.md。
     */
    public Mono<byte[]> exportZip(List<String> names) {
        return Flux.fromIterable(names)
            .concatMap(this::exportOneKnowledgeBase)
            .collectList()
            .map(this::buildZip);
    }

    private Mono<List<ExportEntry>> exportOneKnowledgeBase(String name) {
        return client.fetch(KnowledgeBase.class, name)
            .flatMap(kb -> listAll(name, null).collectList().map(docs -> {
                var dirName = sanitizeDirName(kb.getSpec().getDisplayName());
                List<ExportEntry> entries = new ArrayList<>();
                var config = buildExportConfig(kb.getSpec(), docs);
                entries.add(new ExportEntry(dirName + "/config.json", writeJson(config)));
                for (var doc : docs) {
                    var slug = resolveSlug(doc);
                    var content = doc.getSpec().getRaw() == null
                        ? "" : doc.getSpec().getRaw();
                    entries.add(new ExportEntry(dirName + "/docs/" + slug + ".md",
                        content.getBytes(StandardCharsets.UTF_8)));
                }
                return entries;
            }))
            .defaultIfEmpty(List.<ExportEntry>of());
    }

    private Map<String, Object> buildExportConfig(KnowledgeBase.Spec kbSpec,
        List<KnowledgeBaseDoc> docs) {
        var cfg = new LinkedHashMap<String, Object>();
        cfg.put("version", 1);
        var kb = new LinkedHashMap<String, Object>();
        kb.put("displayName", nullSafe(kbSpec.getDisplayName()));
        kb.put("description", nullSafe(kbSpec.getDescription()));
        kb.put("cover", nullSafe(kbSpec.getCover()));
        kb.put("tags", kbSpec.getTags() == null ? List.of() : kbSpec.getTags());
        kb.put("publicVisible", Boolean.TRUE.equals(kbSpec.getPublicVisible()));
        cfg.put("knowledgeBase", kb);

        Map<String, String> slugByName = new HashMap<>();
        for (var doc : docs) {
            slugByName.put(doc.getMetadata().getName(), resolveSlug(doc));
        }
        var docsArr = new ArrayList<Map<String, Object>>();
        for (var doc : docs) {
            var spec = doc.getSpec();
            var m = new LinkedHashMap<String, Object>();
            m.put("slug", slugByName.get(doc.getMetadata().getName()));
            m.put("title", nullSafe(spec.getTitle()));
            var parentName = spec.getParentName();
            m.put("parent", parentName == null ? "" : slugByName.getOrDefault(parentName, ""));
            m.put("phase", spec.getPhase() == null ? PHASE_DRAFT : spec.getPhase());
            m.put("priority", spec.getPriority());
            m.put("summary", nullSafe(spec.getSummary()));
            m.put("cover", nullSafe(spec.getCover()));
            m.put("author", nullSafe(spec.getAuthor()));
            m.put("creationTime", spec.getCreationTime() == null ? null
                : spec.getCreationTime().toString());
            m.put("publishTime", spec.getPublishTime() == null ? null
                : spec.getPublishTime().toString());
            m.put("file", "docs/" + slugByName.get(doc.getMetadata().getName()) + ".md");
            docsArr.add(m);
        }
        cfg.put("documents", docsArr);
        return cfg;
    }

    private String resolveSlug(KnowledgeBaseDoc doc) {
        var slug = doc.getSpec().getSlug();
        return StringUtils.hasText(slug) ? slug : "doc-" + doc.getMetadata().getName();
    }

    private byte[] writeJson(Map<String, Object> map) {
        try {
            return JsonMapper.builder().build().writeValueAsBytes(map);
        } catch (Exception ex) {
            throw new IllegalStateException("序列化 config.json 失败", ex);
        }
    }

    private byte[] buildZip(List<List<ExportEntry>> groups) {
        var baos = new ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(baos)) {
            for (var group : groups) {
                for (var e : group) {
                    zos.putNextEntry(new ZipEntry(e.path()));
                    zos.write(e.data());
                    zos.closeEntry();
                }
            }
        } catch (Exception ex) {
            throw new IllegalStateException("导出 zip 失败", ex);
        }
        return baos.toByteArray();
    }

    /**
     * 解析 zip，返回其中知识库清单（含是否已存在同名知识库）。
     */
    public Mono<List<ImportPreviewItem>> previewImport(byte[] zip) {
        var infos = parseZip(zip);
        return Flux.fromIterable(infos)
            .concatMap(info -> knowledgeBaseService.findExistingByName(info.kbConfig.displayName())
                .map(kb -> true)
                .defaultIfEmpty(false)
                .map(exists -> new ImportPreviewItem(info.kbConfig.displayName(),
                    info.documents().size(), exists)))
            .collectList();
    }

    /**
     * 执行导入：strategy 为 overwrite（覆盖同名）或 skip（跳过同名）。
     */
    public Mono<List<ImportResultItem>> importFromZip(byte[] zip, String strategy,
        String creator) {
        var infos = parseZip(zip);
        return Flux.fromIterable(infos)
            .concatMap(info -> importOne(info, strategy, creator))
            .collectList();
    }

    /**
     * 执行单个知识库导入（strategy 为 overwrite 或 skip）。
     *
     * <p>overwrite 采用“先建新、验证成功后替换、失败回滚”的安全策略，杜绝中途失败时原数据
     * 已被级联删除的风险：
     * <ol>
     *   <li>先把导入内容完整写入一个临时知识库（使用临时 slug，避免与旧库冲突）；</li>
     *   <li>验证文档数量与 zip 一致（完整校验）后，才删除原同名知识库；</li>
     *   <li>最后把临时库的 slug 恢复为备份中的原名（若提供且唯一）；</li>
     *   <li>若任一步骤失败，删除已创建的临时知识库并回滚，原数据保持不变。</li>
     * </ol>
     */
    private Mono<ImportResultItem> importOne(ImportInfo info, String strategy, String creator) {
        var displayName = info.kbConfig.displayName();
        return knowledgeBaseService.findExistingByName(displayName)
            .flatMap(existing -> {
                if ("skip".equalsIgnoreCase(strategy)) {
                    return Mono.just(new ImportResultItem(displayName, false,
                        "已存在同名知识库，已跳过"));
                }
                var oldKbName = existing.getMetadata().getName();
                var importedRef = new AtomicReference<String>();
                return doImportKnowledgeBase(info, creator, false)
                    .flatMap(newKbName -> {
                        importedRef.set(newKbName);
                        return knowledgeBaseService.delete(oldKbName)
                            .then(restoreSlug(newKbName, nullSafe(info.kbConfig.slug())))
                            .thenReturn(new ImportResultItem(displayName, true,
                                "已覆盖导入，原数据已替换"));
                    })
                    .onErrorResume(err -> {
                        String newKb = importedRef.get();
                        return cleanupImport(newKb)
                            .then(Mono.just(new ImportResultItem(displayName, false,
                                "覆盖导入失败（" + brief(err) + "），已回滚，原数据保留")));
                    });
            })
            // 同名知识库不存在：全新导入
            .switchIfEmpty(Mono.defer(() -> doImportKnowledgeBase(info, creator, true)
                .thenReturn(new ImportResultItem(displayName, true, "导入成功"))));
    }

    /**
     * 全量导入一个知识库到新建扩展，返回新知识库 metadata.name。
     *
     * @param useConfigSlug 是否直接使用 config.json 中的 slug（新库导入时使用）；
     *                      覆盖导入时传 {@code false}，建库先用自动生成 slug（避免与旧库冲突），
     *                      删除旧库后再由 {@link #restoreSlug} 恢复。
     */
    private Mono<String> doImportKnowledgeBase(ImportInfo info, String creator,
        boolean useConfigSlug) {
        var kb = new KnowledgeBase();
        var kbMd = new Metadata();
        kbMd.setName(UUID.randomUUID().toString());
        kb.setMetadata(kbMd);
        var spec = new KnowledgeBase.Spec();
        var c = info.kbConfig;
        spec.setDisplayName(c.displayName());
        spec.setSlug(useConfigSlug ? nullSafe(c.slug()) : null);
        spec.setDescription(nullSafe(c.description()));
        spec.setCover(nullSafe(c.cover()));
        spec.setTags(c.tags());
        spec.setPublicVisible(c.publicVisible());
        kb.setSpec(spec);
        return knowledgeBaseService.create(kb, creator).flatMap(created -> {
            var kbName = created.getMetadata().getName();
            return importDocsToKb(kbName, info, creator).flatMap(count -> {
                int expected = info.documents().size();
                if (count != expected) {
                    return Mono.error(new IllegalStateException(
                        "文档导入不完整（期望 " + expected + "，实际 " + count + "）"));
                }
                return Mono.just(kbName);
            });
        });
    }

    /**
     * 将 zip 中某知识库的全部文档导入到指定知识库，恢复父子关系并刷新统计，返回导入文档数。
     */
    private Mono<Integer> importDocsToKb(String kbName, ImportInfo info, String creator) {
        return Flux.fromIterable(info.documents())
            .concatMap(d -> createImportedDoc(kbName, d, info.contentBySlug(), creator))
            .collectMap(ImportedDocument::slug, ImportedDocument::name, HashMap::new)
            .flatMap(nameBySlug -> Flux.fromIterable(info.documents())
                .filter(d -> StringUtils.hasText(d.parent()))
                .concatMap(d -> {
                    var parentName = nameBySlug.get(d.parent());
                    if (parentName == null) {
                        return Mono.empty();
                    }
                    return client.fetch(KnowledgeBaseDoc.class, nameBySlug.get(d.slug()))
                        .flatMap(pDoc -> {
                            pDoc.getSpec().setParentName(parentName);
                            return client.update(pDoc).then();
                        });
                })
                .then(knowledgeBaseService.refreshStats(kbName))
                .thenReturn(nameBySlug.size()));
    }

    /**
     * 覆盖导入成功后，将新知识库的 slug 恢复为 config.json 中的原名（若提供且未被占用）。
     * 恢复失败（如已被其它知识库占用）时静默保留自动生成 slug，不影响导入成功。
     */
    private Mono<Void> restoreSlug(String kbName, String configSlug) {
        if (!StringUtils.hasText(configSlug)) {
            return Mono.empty();
        }
        return knowledgeBaseService.get(kbName)
            .flatMap(kb -> {
                kb.getSpec().setSlug(configSlug);
                return knowledgeBaseService.update(kbName, kb).then();
            })
            .onErrorResume(e -> Mono.empty());
    }

    /**
     * 回滚：删除新建/部分导入的临时知识库（连同其下文档），原数据不受影响。
     */
    private Mono<Void> cleanupImport(String newKbName) {
        if (newKbName == null) {
            return Mono.empty();
        }
        return knowledgeBaseService.delete(newKbName).onErrorResume(e -> Mono.empty());
    }

    private String brief(Throwable e) {
        var msg = e.getMessage();
        return msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg;
    }

    private Mono<ImportedDocument> createImportedDoc(String kbName, ImportedDocInfo d,
        Map<String, byte[]> contentBySlug, String creator) {
        var doc = new KnowledgeBaseDoc();
        var md = new Metadata();
        md.setName(UUID.randomUUID().toString());
        doc.setMetadata(md);
        var spec = new KnowledgeBaseDoc.Spec();
        spec.setKnowledgeBaseName(kbName);
        spec.setTitle(nullSafe(d.title()));
        spec.setSlug(d.slug());
        // 导入的知识库初始统一处于未发布（draft）状态，由前端「一键发布」补齐正文并按需发布
        spec.setPhase(PHASE_DRAFT);
        spec.setPriority(d.priority());
        spec.setSummary(nullSafe(d.summary()));
        spec.setCover(nullSafe(d.cover()));
        if (StringUtils.hasText(d.author())) {
            spec.setAuthor(d.author());
        }
        if (d.creationTime() != null) {
            spec.setCreationTime(d.creationTime());
        }
        var content = contentBySlug.get(d.slug());
        spec.setRaw(content == null ? ""
            : new String(content, StandardCharsets.UTF_8));
        doc.setSpec(spec);
        return create(kbName, doc, StringUtils.hasText(d.author()) ? d.author() : creator)
            .map(created -> new ImportedDocument(d.slug(), created.getMetadata().getName()));
    }

    private List<ImportInfo> parseZip(byte[] data) {
        var byDir = new LinkedHashMap<String, LinkedHashMap<String, byte[]>>();
        try (var zin = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                var name = entry.getName();
                var idx = name.indexOf('/');
                var dir = idx < 0 ? "root" : name.substring(0, idx);
                var rel = idx < 0 ? name : name.substring(idx + 1);
                if (rel.isEmpty()) {
                    continue;
                }
                var baos = new ByteArrayOutputStream();
                zin.transferTo(baos);
                byDir.computeIfAbsent(dir, k -> new LinkedHashMap<>()).put(rel,
                    baos.toByteArray());
                zin.closeEntry();
            }
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "zip 解析失败: " + ex.getMessage());
        }

        var infos = new ArrayList<ImportInfo>();
        for (var dir : byDir.keySet()) {
            var files = byDir.get(dir);
            var cfgBytes = files.get("config.json");
            if (cfgBytes == null) {
                continue;
            }
            JsonNode cfg;
            try {
                cfg = JsonMapper.builder().build().readTree(cfgBytes);
            } catch (Exception ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "config.json 解析失败");
            }
            var kbNode = cfg.path("knowledgeBase");
            var docsNode = cfg.path("documents");
            var tags = new ArrayList<String>();
            if (kbNode.path("tags").isArray()) {
                kbNode.path("tags").forEach(t -> tags.add(t.asString()));
            }
            var documents = new ArrayList<ImportedDocInfo>();
            var contentBySlug = new HashMap<String, byte[]>();
            for (var node : docsNode) {
                var slug = node.path("slug").asString("");
                if (slug.isEmpty()) {
                    continue;
                }
                var file = node.path("file").asString("");
                var content = !file.isEmpty() ? files.get(file) : null;
                if (content != null) {
                    contentBySlug.put(slug, content);
                }
                documents.add(new ImportedDocInfo(
                    slug,
                    node.path("title").asString(slug),
                    node.path("parent").asString(""),
                    node.path("phase").asString((String) null),
                    node.path("priority").isNull() ? null : node.path("priority").asInt(),
                    node.path("summary").asString(""),
                    node.path("cover").asString(""),
                    node.path("author").asString(""),
                    parseInstantOrNull(node.path("creationTime").asString((String) null)),
                    parseInstantOrNull(node.path("publishTime").asString((String) null))
                ));
            }
            infos.add(new ImportInfo(dir,
                new ImportedKbConfig(
                    kbNode.path("displayName").asString(dir),
                    kbNode.path("slug").asString(""),
                    kbNode.path("description").asString(""),
                    kbNode.path("cover").asString(""),
                    tags,
                    kbNode.path("publicVisible").asBoolean(false)
                ),
                documents,
                contentBySlug));
        }
        return infos;
    }

    private Instant parseInstantOrNull(String s) {
        if (!StringUtils.hasText(s)) {
            return null;
        }
        try {
            return Instant.parse(s);
        } catch (Exception e) {
            return null;
        }
    }

    private String nullSafe(String s) {
        return s == null ? "" : s;
    }

    private String sanitizeDirName(String s) {
        var r = nullSafe(s).replaceAll("[\\\\/:*?\"<>|\\s]+", "_").replaceAll("_+", "_");
        return r.isBlank() ? "knowledge-base" : r;
    }

    private record ExportEntry(String path, byte[] data) {
    }

    private record ImportInfo(String dir, ImportedKbConfig kbConfig,
        List<ImportedDocInfo> documents, Map<String, byte[]> contentBySlug) {
    }

    private record ImportedKbConfig(String displayName, String slug, String description,
        String cover, List<String> tags, boolean publicVisible) {
    }

    private record ImportedDocInfo(String slug, String title, String parent, String phase,
        Integer priority, String summary, String cover, String author, Instant creationTime,
        Instant publishTime) {
    }

    private record ImportedDocument(String slug, String name) {
    }

    /**
     * 文档树节点 DTO。
     */
    @Data
    @Builder
    public static class DocTreeNode {

        private String name;
        private String title;
        private String slug;
        private String phase;
        private Instant publishTime;
        private Integer priority;
        private String parentName;
        private List<DocTreeNode> children;

        public static DocTreeNode from(KnowledgeBaseDoc doc) {
            var spec = doc.getSpec();
            return DocTreeNode.builder()
                .name(doc.getMetadata().getName())
                .title(spec.getTitle())
                .slug(spec.getSlug())
                .phase(spec.getPhase())
                .publishTime(spec.getPublishTime())
                .priority(spec.getPriority())
                .parentName(spec.getParentName())
                .children(new ArrayList<>())
                .build();
        }
    }

    /**
     * 扁平化后的树节点：按先序遍历展开，供模板平铺渲染。
     *
     * <p>不要在模板里用 Thymeleaf 递归片段渲染树——在 WebFlux 响应式流式渲染下，
     * 递归片段（自引用或跨模板）对大树渲染不可靠，会导致响应流中断。
     *
     * @param slug      文档标识（slug 为空时回退 metadata.name）
     * @param name      metadata.name
     * @param title     标题
     * @param depth     层级（根为 0）
     * @param liClass   li 的样式类（含缩进 md-dN 与 md-has-child/md-leaf），后端算好，
     *                  模板直接输出；避免在模板里做带冒号的字符串拼接（Thymeleaf 解析器会失败）
     * @param dir       是否含子文档（目录模式下显示为文件夹）
     * @param childCount 直接子文档数
     * @param parentSlug 父文档标识（根为空）
     * @param ancestors  全部祖先 slug（含自身），空格分隔，供折叠级联隐藏
     */
    public record TreeFlatNode(String slug, String name, String title, int depth, String liClass,
                               boolean dir, int childCount, String parentSlug,
                               String ancestors) {
    }

    /**
     * 缩进层级上限（对应 CSS 中的 li.md-d0 ~ li.md-d8）。
     */
    private static final int MAX_INDENT_DEPTH = 8;

    /**
     * 将文档树先序遍历展开为扁平节点列表（保持原树顺序）。
     *
     * @param catalog 是否目录模式：目录模式下初始仅展开第一个目录（其余目录折叠，
     *                以 md-fold 类输出），配合前端「点击目录行 = 展开/折叠切换」的交互；
     *                父子文档模式保持全部展开。
     */
    public static List<TreeFlatNode> flattenTree(List<DocTreeNode> tree, boolean catalog) {
        List<TreeFlatNode> out = new ArrayList<>();
        if (tree == null) {
            return out;
        }
        walkTree(tree, 0, "", "", catalog, new boolean[]{false}, out);
        return out;
    }

    private static void walkTree(List<DocTreeNode> nodes, int depth, String parentSlug,
                                 String ancestors, boolean catalog, boolean[] firstDirSeen,
                                 List<TreeFlatNode> out) {
        for (DocTreeNode node : nodes) {
            boolean dir = node.getChildren() != null && !node.getChildren().isEmpty();
            String slug = StringUtils.hasText(node.getSlug()) ? node.getSlug() : node.getName();
            String chain = ancestors.isEmpty() ? slug : ancestors + " " + slug;
            String liClass = "md-d" + Math.min(depth, MAX_INDENT_DEPTH)
                + (dir ? " md-has-child" : " md-leaf");
            // 目录模式：初始仅展开第一个目录，其余目录折叠（点击目录行可切换）
            if (catalog && dir) {
                if (!firstDirSeen[0]) {
                    firstDirSeen[0] = true;
                } else {
                    liClass += " md-fold";
                }
            }
            out.add(new TreeFlatNode(slug, node.getName(), node.getTitle(), depth, liClass,
                dir, dir ? node.getChildren().size() : 0, parentSlug, chain));
            if (dir) {
                walkTree(node.getChildren(), depth + 1, slug, chain, catalog, firstDirSeen, out);
            }
        }
    }

    /**
     * 导入预览项：单个知识库的名称、文档数与是否已存在。
     */
    public record ImportPreviewItem(String displayName, int docCount, boolean exists) {
    }

    /**
     * 导入结果项：单个知识库的导入结果。
     */
    public record ImportResultItem(String displayName, boolean imported, String message) {
    }
}

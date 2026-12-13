package run.sitesync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.data.domain.Sort;
import run.halo.app.core.extension.Menu;
import run.halo.app.core.extension.MenuItem;
import run.halo.app.core.extension.content.*;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.GVK;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Unstructured;

/** Only the spec (or selected ConfigMap keys) is managed. Halo owns status and lifecycle metadata. */
final class Resources {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final String HASH = "site-sync.halo.run/applied-sha256";
    private static final String SOURCE = System.getenv().getOrDefault("HALO_SYNC_SOURCE", "");
    private static final String RAW = "content.halo.run/keep-raw";
    private static final String THEME = "theme-fuwari-configMap";
    private static final String CONTENT = "content.halo.run";
    private static final Map<String, List<String>> CONFIG_FIELDS = Map.of(
        "basic", List.of("title", "subtitle", "language", "logo", "favicon"),
        "style", List.of("color_scheme", "enable_change_color_scheme"),
        "post", List.of("enable_toc", "toc_depth", "content_size", "content_theme"));
    private static final java.util.regex.Pattern PRIVATE_FIELD = java.util.regex.Pattern.compile(
        "password|passwd|token|secret|credential|apikey|accesskey|privatekey|authorization|permission|account|role|email");
    private static final Set<String> SUBJECTS = Set.of("Post", "SinglePage");
    private static final Set<String> SLUGS = Set.of("Post", "SinglePage", "Category", "Tag");
    private static final Map<String, List<String>> SCOPES = Map.of(
        "content", List.of("Tag", "Category", "Snapshot", "Post", "SinglePage"),
        "moments", List.of("Moment"), "menus", List.of("MenuItem", "Menu"),
        "settings", List.of("ConfigMap"));
    private final ExtensionClient client;

    Resources(ExtensionClient client) { this.client = client; }

    // SchemeManager.get(Class) resolves the registered scheme by GVK. This lookup-only type is
    // never registered or instantiated, so the Moments plugin remains optional.
    @GVK(group = "moment.halo.run", version = "v1alpha1", kind = "Moment", plural = "moments", singular = "moment")
    private static final class MomentLookup extends AbstractExtension {}

    private static final Map<String, Class<? extends Extension>> TYPES = Map.of(
        "Menu", Menu.class, "MenuItem", MenuItem.class, "ConfigMap", ConfigMap.class, "Tag", Tag.class,
        "Category", Category.class, "Snapshot", Snapshot.class, "Post", Post.class,
        "SinglePage", SinglePage.class, "Moment", MomentLookup.class);

    private record Key(String kind, String name) {
        GroupVersionKind gvk() { return GroupVersionKind.fromExtension(TYPES.get(kind)); }
        @Override public String toString() { return kind + "/" + name; }
    }

    private static List<String> kinds(Set<String> scopes) {
        return List.of("content", "moments", "menus", "settings").stream()
            .filter(scopes::contains).flatMap(s -> SCOPES.get(s).stream()).toList();
    }

    private List<String> names(String kind) {
        if (kind.equals("ConfigMap")) return List.of("system", THEME);
        return client.listAllNames(TYPES.get(kind), new ListOptions(), Sort.unsorted())
            .stream().sorted().toList();
    }

    private ObjectNode fetch(Key key) {
        return client.fetch(key.gvk(), key.name).map(u -> (ObjectNode) JSON.valueToTree(u.getData())).orElse(null);
    }

    private static boolean removed(JsonNode node) {
        return node.path("metadata").hasNonNull("deletionTimestamp") || node.at("/spec/deleted").asBoolean()
            || node.at("/metadata/labels/content.halo.run~1deleted").asBoolean();
    }

    List<JsonNode> export(Set<String> scopes) {
        var result = new ArrayList<JsonNode>();
        for (String kind : kinds(scopes)) {
            for (String name : names(kind)) {
                var key = new Key(kind, name);
                var node = fetch(key);
                if (node == null || removed(node)) continue;
                var safe = project(key, node);
                if (!kind.equals("ConfigMap") || !safe.path("data").isEmpty()) result.add(safe);
            }
        }
        var subjects = new HashSet<Key>();
        for (var node : result) subjects.add(keyOf(node));
        result.removeIf(n -> n.path("kind").asText().equals("Snapshot") && !subjects.contains(subject(n)));
        return result;
    }

    private static Key keyOf(JsonNode node) {
        return new Key(node.path("kind").asText(""), node.at("/metadata/name").asText(""));
    }

    private static Key subject(JsonNode node) {
        var ref = node.at("/spec/subjectRef");
        return new Key(ref.path("kind").asText(), ref.path("name").asText());
    }

    private static ObjectNode project(Key key, JsonNode node) {
        var out = JSON.createObjectNode().put("apiVersion", key.gvk().groupVersion().toString()).put("kind", key.kind);
        var meta = out.putObject("metadata").put("name", key.name);
        if (key.kind.equals("ConfigMap")) {
            var data = out.putObject("data");
            for (String group : key.name.equals("system") ? List.of("basic") : List.of("style", "post")) {
                var values = groupData(node, group);
                var filtered = JSON.createObjectNode();
                for (String field : CONFIG_FIELDS.get(group)) {
                    var value = values.path(field);
                    if (allowed(group, field, value)) filtered.set(field, value);
                }
                if (!filtered.isEmpty()) data.put(group, filtered.toString());
            }
        } else {
            if (!node.path("spec").isObject() || node.path("spec").isEmpty()) throw new IllegalArgumentException("缺少资源规格");
            ObjectNode spec = (ObjectNode) node.path("spec").deepCopy();
            spec.retain(switch (key.kind) {
                case "Post", "SinglePage" -> List.of("title", "slug", "releaseSnapshot", "headSnapshot", "baseSnapshot",
                    "owner", "template", "cover", "deleted", "publish", "publishTime", "pinned", "allowComment", "visible",
                    "priority", "excerpt", "categories", "tags", "htmlMetas");
                case "Snapshot" -> List.of("subjectRef", "rawType", "rawPatch", "contentPatch", "parentSnapshotName",
                    "lastModifyTime", "owner", "contributors");
                case "Tag" -> List.of("displayName", "slug", "description", "color", "cover");
                case "Category" -> List.of("displayName", "slug", "description", "cover", "template", "postTemplate",
                    "priority", "parent", "children");
                case "Menu" -> List.of("displayName", "menuItems");
                case "MenuItem" -> List.of("displayName", "href", "routeRef", "target", "priority", "menuName",
                    "parent", "children", "targetRef");
                case "Moment" -> List.of("content", "owner", "releaseTime", "visible", "tags", "approved", "approvedTime");
                default -> throw new IllegalArgumentException();
            });
            if (spec.isEmpty()) throw new IllegalArgumentException();
            stripPrivateFields(spec);
            out.set("spec", spec);
            if (key.kind.equals("Snapshot") && node.at("/metadata/annotations").path(RAW).asBoolean()) {
                meta.putObject("annotations").put(RAW, "true");
            }
        }
        return out;
    }

    private static void stripPrivateFields(JsonNode node) {
        if (node.isObject()) {
            var names = node.fieldNames();
            while (names.hasNext()) {
                String name = names.next().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
                if (PRIVATE_FIELD.matcher(name).find()) names.remove();
            }
        }
        if (node.isContainerNode()) node.forEach(Resources::stripPrivateFields);
    }

    private static boolean allowed(String group, String field, JsonNode value) {
        String s = value.asText("");
        return switch (group + "." + field) {
            case "basic.title", "basic.subtitle" -> value.isTextual() && s.length() <= 512 && !s.contains("://");
            case "basic.language" -> value.isTextual() && s.matches("[A-Za-z_-]{2,32}");
            case "basic.logo", "basic.favicon" -> value.isTextual() && s.matches("/(?!/)[\\p{L}0-9_./%~-]+|");
            case "style.color_scheme" -> Set.of("auto", "dark", "light").contains(s);
            case "style.enable_change_color_scheme", "post.enable_toc" -> value.isBoolean();
            case "post.toc_depth" -> value.isIntegralNumber() && value.canConvertToInt() && value.asInt() >= 1 && value.asInt() <= 6;
            case "post.content_size", "post.content_theme" -> s.matches("prose-[a-z0-9-]{1,20}");
            default -> false;
        };
    }

    private static ObjectNode groupData(JsonNode node, String group) {
        var data = node.path("data").path(group);
        if (data.isMissingNode()) return JSON.createObjectNode();
        try {
            if (data.isTextual() && JSON.readTree(data.textValue()) instanceof ObjectNode values) return values;
        } catch (IOException ignored) { /* Never log a ConfigMap or its parser diagnostics. */ }
        throw new IllegalArgumentException("配置分组格式无效");
    }

    private static String digest(Key key, ObjectNode local) {
        var canonical = project(key, local);
        // Local edits may change a managed setting to a value we never export (e.g. an absolute
        // logo URL). Include that value in the local fingerprint so a later pull cannot overwrite it.
        if (key.kind.equals("ConfigMap")) {
            var data = canonical.putObject("data");
            for (String group : key.name.equals("system") ? List.of("basic") : List.of("style", "post")) {
                data.set(group, groupData(local, group).retain(CONFIG_FIELDS.get(group)));
            }
        }
        try {
            byte[] bytes = JSON.writeValueAsBytes(List.of(SOURCE, JSON.convertValue(canonical, Map.class)));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法计算资源摘要");
        }
    }

    private static ObjectNode merge(Key key, ObjectNode old, ObjectNode safe) {
        if (old == null) return safe.deepCopy();
        var out = old.deepCopy();
        if (key.kind.equals("ConfigMap")) {
            safe.path("data").fieldNames().forEachRemaining(g -> {
                var merged = groupData(old, g);
                merged.setAll(groupData(safe, g));
                out.withObject("/data").put(g, merged.toString());
            });
        } else {
            // Never discard plugin-specific or private local fields omitted by the projection.
            var spec = out.withObject("/spec");
            project(key, old).path("spec").fieldNames().forEachRemaining(spec::remove);
            spec.setAll((ObjectNode) safe.path("spec"));
            if (key.kind.equals("Snapshot")) {
                var marks = out.withObject("/metadata/annotations");
                if (safe.at("/metadata/annotations").has(RAW)) marks.put(RAW, "true");
                else marks.remove(RAW);
            }
        }
        return out;
    }

    private record Plan(ObjectNode target, String action) {}

    private Plan plan(Key key, ObjectNode safe) {
        var old = fetch(key);
        if (old != null && removed(old)) return new Plan(null, "冲突，副站资源已回收");
        var target = merge(key, old, safe);
        String next = digest(key, target);
        String action = "新增";
        if (old != null) {
            String current = digest(key, old);
            String previous = old.at("/metadata/annotations").path(HASH).asText("");
            if (current.equals(next) && current.equals(previous)) return new Plan(null, "无变化");
            if (!previous.isEmpty() && !current.equals(previous)) return new Plan(null, "冲突，副站已修改");
            if (previous.isEmpty() && !current.equals(next)) return new Plan(null, "冲突，副站已有不同资源");
            action = previous.isEmpty() ? "登记" : "更新";
        }
        target.withObject("/metadata/annotations").put(HASH, next);
        return new Plan(target, action);
    }

    private static boolean valid(Key key, JsonNode node, List<String> allowedKinds) {
        return allowedKinds.contains(key.kind) && key.name.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,252}")
            && key.gvk().groupVersion().toString().equals(node.path("apiVersion").asText())
            && (!key.kind.equals("ConfigMap") || Set.of("system", THEME).contains(key.name)) && !removed(node);
    }

    List<String> apply(List<JsonNode> items, Set<String> scopes, boolean write) {
        var messages = new ArrayList<String>();
        var allowedKinds = kinds(scopes);
        var incoming = new LinkedHashMap<Key, ObjectNode>();
        var blocked = new HashMap<Key, String>();
        for (JsonNode node : items) {
            if (node == null || !valid(keyOf(node), node, allowedKinds)) {
                messages.add("跳过，资源类型、名称、范围或状态无效");
                continue;
            }
            var key = keyOf(node);
            try {
                var safe = project(key, node);
                if (key.kind.equals("ConfigMap") && safe.path("data").isEmpty()) throw new IllegalArgumentException();
                var prior = incoming.putIfAbsent(key, safe);
                if (prior != null) {
                    messages.add("跳过，重复资源 " + key);
                    if (!prior.equals(safe)) blocked.put(key, "冲突，重复资源内容不一致");
                }
            } catch (RuntimeException e) {
                messages.add("跳过，资源规格无效 " + key);
                blocked.put(key, "冲突，重复资源格式无效");
            }
        }
        var plans = new LinkedHashMap<Key, Plan>();
        for (var kind : allowedKinds) {
            if (SLUGS.contains(kind)) checkSlugs(kind, incoming, blocked);
            incoming.forEach((key, safe) -> {
                if (!kind.equals(key.kind) || blocked.containsKey(key)) return;
                var plan = plan(key, safe);
                if (plan.action.startsWith("冲突")) blocked.put(key, plan.action);
                else plans.put(key, plan);
            });
        }
        checkReferences(incoming, blocked);
        checkSnapshots(incoming, blocked);
        for (var key : incoming.keySet()) {
            if (blocked.containsKey(key)) messages.add(blocked.get(key) + " " + key);
        }
        var unchanged = new ArrayList<String>();
        plans.forEach((key, plan) -> {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            if (blocked.containsKey(key)) return;
            if (plan.target == null) {
                unchanged.add(plan.action + " " + key);
                return;
            }
            if (write) {
                var resource = new Unstructured(JSON.convertValue(plan.target, Map.class));
                if (plan.action.equals("新增")) client.create(resource);
                else client.update(resource); // includes the fetched metadata.version for optimistic locking
            }
            messages.add((write ? "" : "将") + plan.action + " " + key);
        });
        messages.addAll(unchanged);
        return messages;
    }

    private void checkSlugs(String kind, Map<Key, ObjectNode> items, Map<Key, String> blocked) {
        if (items.keySet().stream().noneMatch(k -> kind.equals(k.kind))) return;
        var owners = new HashMap<String, Key>();
        for (String name : names(kind)) {
            var key = new Key(kind, name);
            var local = fetch(key);
            if (local != null) owners.put(local.at("/spec/slug").asText().toLowerCase(Locale.ROOT), key);
        }
        items.forEach((key, value) -> {
            if (!kind.equals(key.kind)) return;
            String slug = value.at("/spec/slug").asText("").strip().toLowerCase(Locale.ROOT);
            var owner = owners.putIfAbsent(slug, key);
            if (slug.isBlank() || owner != null && !owner.equals(key)) blocked.put(key, "冲突，别名为空或已占用");
        });
    }

    private static void checkReferences(Map<Key, ObjectNode> items, Map<Key, String> blocked) {
        // A menu and its items form one graph. A blocked child must not be linked to a live menu.
        var dependents = new HashMap<Key, Set<Key>>();
        items.forEach((key, value) -> {
            var spec = value.path("spec");
            switch (key.kind) {
                case "Post" -> {
                    for (var tag : spec.path("tags")) link(key, new Key("Tag", tag.asText()), false, dependents);
                    for (var cat : spec.path("categories")) link(key, new Key("Category", cat.asText()), false, dependents);
                }
                case "Menu" -> {
                    for (var child : spec.path("menuItems")) link(key, new Key("MenuItem", child.asText()), true, dependents);
                }
                case "Category", "MenuItem" -> {
                    for (var child : spec.path("children")) link(key, new Key(key.kind, child.asText()), true, dependents);
                    String parent = spec.path("parent").asText("");
                    if (!parent.isBlank()) link(key, new Key(key.kind, parent), true, dependents);
                    String menu = spec.path("menuName").asText("");
                    if (!menu.isBlank()) link(key, new Key("Menu", menu), true, dependents);
                }
                default -> { }
            }
        });
        var queue = new ArrayDeque<>(blocked.keySet());
        dependents.keySet().stream().filter(k -> !items.containsKey(k)).forEach(queue::add);
        while (!queue.isEmpty()) {
            for (var dependent : dependents.getOrDefault(queue.remove(), Set.of())) {
                if (blocked.putIfAbsent(dependent, "冲突，关联资源不可用") == null) queue.add(dependent);
            }
        }
    }

    private static void link(Key item, Key dependency, boolean bidirectional, Map<Key, Set<Key>> dependents) {
        dependents.computeIfAbsent(dependency, k -> new HashSet<>()).add(item);
        if (bidirectional) dependents.computeIfAbsent(item, k -> new HashSet<>()).add(dependency);
    }

    private static void checkSnapshots(Map<Key, ObjectNode> items, Map<Key, String> blocked) {
        items.forEach((key, value) -> {
            if (key.kind.equals("Snapshot")) {
                var owner = subject(value);
                if (!SUBJECTS.contains(owner.kind) || !items.containsKey(owner)
                    || !CONTENT.equals(value.at("/spec/subjectRef/group").asText())) {
                    blocked.put(key, "跳过，快照归属无效");
                }
                if (blocked.containsKey(key) && items.containsKey(owner)) blocked.putIfAbsent(owner, "冲突，关联快照不可用");
            }
        });
        items.forEach((key, value) -> {
            if (!SUBJECTS.contains(key.kind)) return;
            for (String field : List.of("baseSnapshot", "headSnapshot", "releaseSnapshot")) {
                String name = value.path("spec").path(field).asText("");
                if (name.isBlank() && field.equals("releaseSnapshot") && !value.at("/spec/publish").asBoolean()) continue;
                var snapshot = items.get(new Key("Snapshot", name));
                if (snapshot == null || !key.equals(subject(snapshot))) blocked.putIfAbsent(key, "冲突，缺少对应快照");
            }
        });
        items.forEach((key, value) -> {
            if (key.kind.equals("Snapshot") && blocked.containsKey(subject(value))) blocked.putIfAbsent(key, "跳过，关联内容有冲突");
        });
    }
}

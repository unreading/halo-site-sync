package run.sitesync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.reflect.Proxy;
import java.util.*;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.Unstructured;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.Extension;
import static org.junit.jupiter.api.Assertions.*;

class ResourcesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> ALL = Set.of("menus", "content", "settings", "moments");
    private static final String HASH = "site-sync.halo.run/applied-sha256";
    private final Map<String, ObjectNode> db = new HashMap<>();
    private int writes;

    private final ExtensionClient client = (ExtensionClient) Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[]{ExtensionClient.class}, (proxy, method, args) -> switch (method.getName()) {
            case "listAllNames" -> {
                var kind = Scheme.getGvkFromType(((Class<?>) args[0]).asSubclass(Extension.class)).kind();
                yield db.values().stream().filter(n -> n.path("kind").asText().equals(kind))
                    .map(n -> n.at("/metadata/name").asText()).toList();
            }
            case "fetch" -> {
                var gvk = (GroupVersionKind) args[0];
                var node = db.get(gvk.kind() + "/" + args[1]);
                if (node != null) assertEquals(node.path("apiVersion").asText(), gvk.groupVersion().toString());
                yield Optional.ofNullable(node).map(n -> new Unstructured(JSON.convertValue(n, Map.class)));
            }
            case "create", "update" -> {
                var item = (Unstructured) args[0];
                String key = item.getKind() + "/" + item.getMetadata().getName();
                ObjectNode node = JSON.valueToTree(item.getData());
                assertEquals(method.getName().equals("update"), db.containsKey(key));
                if (db.containsKey(key)) assertEquals(db.get(key).at("/metadata/version"), node.at("/metadata/version"));
                node.withObject("/metadata").put("version", ++writes);
                db.put(key, node);
                yield null;
            }
            default -> throw new AssertionError(method.getName());
        });
    private final Resources engine = new Resources(client);

    private static ObjectNode item(String kind, String name) {
        String prefix = switch (kind) {
            case "Menu", "MenuItem", "ConfigMap" -> "";
            case "Moment" -> "moment.halo.run/";
            default -> "content.halo.run/";
        };
        var node = JSON.createObjectNode().put("apiVersion", prefix + "v1alpha1").put("kind", kind);
        node.putObject("metadata").put("name", name);
        return node;
    }
    private static ObjectNode tag(String name) {
        var node = item("Tag", name);
        node.putObject("spec").put("displayName", name).put("slug", name);
        return node;
    }

    @Test void previewCreateUpdateAndProtectLocalEdit() {
        var node = tag("one");
        node.withObject("/metadata").put("version", 55).putObject("annotations").put(HASH, "forged");
        node.putObject("status").put("count", 9);
        assertTrue(engine.apply(List.of(node), ALL, false).getFirst().startsWith("将新增"));
        assertTrue(db.isEmpty());
        engine.apply(List.of(node, node), ALL, true);
        assertEquals(1, writes);
        assertFalse(db.get("Tag/one").has("status"));
        assertNotEquals("forged", db.get("Tag/one").at("/metadata/annotations").path(HASH).asText());
        assertFalse(engine.export(ALL).toString().contains(HASH));
        engine.apply(List.of(node), ALL, true);
        assertEquals(1, writes);
        node.withObject("/spec").put("displayName", "new");
        engine.apply(List.of(node), ALL, true);
        assertEquals(2, writes);
        db.get("Tag/one").withObject("/spec").put("displayName", "local");
        assertTrue(engine.apply(List.of(node), ALL, true).getFirst().contains("副站已修改"));
        assertEquals(2, writes);
    }

    @Test void rejectsForeignGroupsOutOfScopeAndSlugCollision() {
        db.put("Tag/existing", tag("existing"));
        var collision = tag("other");
        collision.withObject("/spec").put("slug", "EXISTING");
        var reserved = item("ConfigMap", "halo-site-sync-local");
        reserved.putObject("data").put("style", "{\"color_scheme\":\"dark\"}");
        engine.apply(List.of(collision, reserved, tag("bad").put("apiVersion", "x/v1"),
            item("Secret", "credentials"), tag("../x")), ALL, true);
        engine.apply(List.of(tag("fresh")), Set.of("moments"), true);
        assertEquals(0, writes);
    }

    @Test void preservesPrivateSettingsAndRejectsFirstConflict() {
        var config = item("ConfigMap", "system");
        config.putObject("data").put("basic", "{\"externalUrl\":\"https://local\",\"title\":\"Blog\",\"token\":\"private\"}")
            .put("smtp", "private");
        db.put("ConfigMap/system", config);
        var safe = engine.export(ALL).getFirst();
        assertFalse(safe.toString().contains("private"));
        assertFalse(safe.toString().contains("local"));
        var incoming = config.deepCopy();
        incoming.withObject("/data").put("basic", "{\"title\":\"New\",\"externalUrl\":\"https://remote\"}");
        assertTrue(engine.apply(List.of(incoming), ALL, true).getFirst().startsWith("冲突"));
        engine.apply(List.of(safe), ALL, true);
        engine.apply(List.of(incoming), ALL, true);
        var result = db.get("ConfigMap/system");
        assertTrue(result.toString().contains("local"));
        assertTrue(result.toString().contains("New"));
        assertFalse(result.toString().contains("remote"));
        assertEquals("private", result.at("/data/smtp").asText());
        assertEquals(2, writes);
    }

    @Test void protectsLocalAbsoluteLogoEvenThoughItCannotBeExported() {
        var config = item("ConfigMap", "system");
        config.putObject("data").put("basic", "{\"title\":\"Site\"}");
        engine.apply(List.of(config), ALL, true);
        db.get("ConfigMap/system").withObject("/data")
            .put("basic", "{\"title\":\"Site\",\"logo\":\"https://local/icon\"}");
        assertFalse(engine.export(ALL).toString().contains("local"));
        config.withObject("/data").put("basic", "{\"title\":\"Site\",\"logo\":\"/icon.png\"}");
        assertTrue(engine.apply(List.of(config), ALL, true).getFirst().contains("副站已修改"));
        assertEquals(1, writes);
    }

    @Test void duplicateAndRemovedRecordsAreNeverOverwritten() {
        var dupe = tag("same");
        dupe.withObject("/spec").put("displayName", "different");
        var removed = tag("removed");
        removed.withObject("/metadata").put("deletionTimestamp", "2020-01-01T00:00:00Z");
        db.put("Tag/removed", removed);
        var result = engine.apply(List.of(dupe, tag("same"), tag("removed")), ALL, true);
        assertEquals(3, result.size());
        assertEquals(0, writes);
        assertTrue(engine.export(ALL).isEmpty());
    }

    @Test void snapshotConflictBlocksPublicationAndOwnerConflictBlocksSnapshots() {
        var post = item("Post", "blog");
        post.putObject("spec").put("slug", "blog").put("headSnapshot", "v1").put("baseSnapshot", "v1")
            .put("releaseSnapshot", "v1").put("publish", true);
        var shot = item("Snapshot", "v1");
        shot.withObject("/metadata/annotations").put("content.halo.run/keep-raw", "true");
        shot.putObject("spec").put("rawPatch", "a").putObject("subjectRef").put("group", "content.halo.run")
            .put("kind", "Post").put("name", "blog");
        engine.apply(List.of(post), ALL, true);
        assertEquals(0, writes);
        db.put("Snapshot/v1", shot.deepCopy());
        shot.withObject("/spec").put("rawPatch", "b");
        engine.apply(List.of(post, shot), ALL, true);
        assertEquals(0, writes);
        db.clear();
        engine.apply(List.of(post, shot), ALL, true);
        assertEquals(1, db.get("Snapshot/v1").at("/metadata/version").asInt());
        assertTrue(db.get("Snapshot/v1").at("/metadata/annotations/content.halo.run~1keep-raw").asBoolean());
        db.get("Post/blog").withObject("/spec").put("title", "local");
        shot.withObject("/spec").put("rawPatch", "c");
        engine.apply(List.of(post, shot), ALL, true);
        assertEquals(2, writes);
    }

    @Test void menuItemConflictBlocksTheEntireMenuTree() {
        var menu = item("Menu", "header");
        menu.putObject("spec").putArray("menuItems").add("root");
        var root = item("MenuItem", "root");
        root.putObject("spec").putArray("children").add("leaf");
        var leaf = item("MenuItem", "leaf");
        leaf.putObject("spec").put("href", "/local");
        db.put("MenuItem/leaf", leaf.deepCopy());
        leaf.withObject("/spec").put("href", "/remote");
        var results = engine.apply(List.of(menu, leaf, root), ALL, true);
        assertEquals(3, results.size());
        assertTrue(results.stream().allMatch(s -> s.startsWith("冲突")));
        assertEquals(0, writes);
    }

    @Test void momentAndMenuAndThemeRoundTripWithoutSecrets() {
        var moment = item("Moment", "moment");
        moment.putObject("spec").put("password", "private").putObject("content").put("html", "Hello").put("token", "private");
        var menu = item("Menu", "m");
        menu.putObject("spec").put("displayName", "Menu");
        var theme = item("ConfigMap", "theme-fuwari-configMap");
        theme.putObject("data").put("style", "{\"color_scheme\":\"auto\",\"password\":\"private\"}").put("profile", "private");
        engine.apply(List.of(moment, menu, theme), ALL, true);
        var safe = engine.export(ALL);
        assertEquals(3, safe.size());
        assertTrue(safe.toString().contains("Hello"));
        assertTrue(safe.toString().contains("color_scheme"));
        assertFalse(db.toString().contains("private"));
        engine.apply(safe, ALL, true);
        assertEquals(3, writes);
    }
}

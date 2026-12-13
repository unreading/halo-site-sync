package run.sitesync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;

@Component
public class SyncService {
    static final String STORE = "halo-site-sync-local";
    static final Set<String> ALLOWED = Set.of("content", "moments", "menus", "settings", "attachments");
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SyncService.class);
    public record Options(boolean automatic, int minutes, Set<String> scopes) {
        public Options {
            if (minutes < 5 || minutes > 1440 || scopes == null || scopes.isEmpty() || !ALLOWED.containsAll(scopes))
                throw new IllegalArgumentException();
            scopes = Set.copyOf(scopes);
        }
    }
    public record Entry(String time, String mode, String summary, List<String> details) {}
    public record State(String source, Options options, List<Entry> history) {}
    public record Status(boolean configured, String source, boolean automatic, int minutes,
                         Set<String> scopes, boolean running, List<Entry> history) {}
    public record Manifest(int protocol, Set<String> scopes, List<JsonNode> items, List<JsonNode> files) {}
    private final ExtensionClient client;
    private final Resources resources;
    private final Media media;
    private final Peer peer = Peer.environment();
    private final boolean exporting = "true".equalsIgnoreCase(System.getenv("HALO_SYNC_EXPORT"));
    private final ObjectMapper mapper = new ObjectMapper();
    private Options options = new Options(false, 30, Set.of("content"));
    private final Deque<Entry> history = new ArrayDeque<>();
    private ScheduledExecutorService worker;
    private ScheduledFuture<?> pending;
    private boolean running;

    public SyncService(ExtensionClient client, @Value("${halo.work-dir}") String workDir) {
        this.client = client;
        resources = new Resources(client);
        media = new Media(client, Path.of(workDir));
    }
    private String source() { return peer == null ? "" : peer.origin; }
    synchronized void start() {
        if (worker != null) return;
        worker = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("halo-site-sync").factory());
        try {
            var stored = client.fetch(ConfigMap.class, STORE);
            if (stored.isPresent()) {
                var state = mapper.readValue(stored.get().getData().get("state"),State.class);
                if (source().equals(state.source()) && peer != null) {
                    history.addAll(state.history());
                    options = state.options();
                }
            }
        } catch (Exception badState) { log.warn("Cannot load local sync settings, automatic sync disabled"); }
        schedule();
    }
    synchronized void stop() {
        if (worker != null) worker.shutdownNow();
        worker = null;
    }
    private void persist(Options value) {
        try {
            var existing = client.fetch(ConfigMap.class,STORE);
            var cm = existing.orElseGet(ConfigMap::new);
            if (existing.isEmpty()) {
                var metadata = new Metadata(); metadata.setName(STORE); cm.setMetadata(metadata);
            }
            var data = new HashMap<String,String>();
            if (cm.getData() != null) data.putAll(cm.getData());
            data.put("state",mapper.writeValueAsString(new State(source(),value,List.copyOf(history))));
            cm.setData(data);
            if (existing.isPresent()) client.update(cm); else client.create(cm);
        } catch (Exception e) { throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,"无法保存同步设置"); }
    }
    private synchronized void schedule() {
        if (pending != null) pending.cancel(false);
        if (worker != null && !running && options.automatic() && peer != null)
            pending = worker.schedule(this::automatic,options.minutes(),TimeUnit.MINUTES);
    }
    private synchronized void automatic() {
        if (!running && options.automatic() && worker != null) submit("auto");
    }
    synchronized Status status() {
        return new Status(peer != null,source(),options.automatic(),options.minutes(),options.scopes(),running,List.copyOf(history));
    }
    synchronized Status save(Options value) {
        if (running || (value.automatic() && peer == null)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        persist(value); options = value; schedule(); return status();
    }
    synchronized Status submit(String mode) {
        if (running || worker == null || peer == null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        running = true;
        schedule();
        var scopes = options.scopes();
        worker.execute(() -> run(mode,scopes));
        return status();
    }
    private void run(String mode, Set<String> scopes) {
        boolean write = !"preview".equals(mode);
        List<String> details = new ArrayList<>();
        String summary = "未完成，请重新预检";
        try (var http = Peer.http()) {
            var data = peer.load(http,scopes);
            if (scopes.contains("attachments")) details.addAll(media.apply(data.files(),write,id -> peer.file(http,id)));
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            if (scopes.stream().anyMatch(s -> !s.equals("attachments")))
                details.addAll(resources.apply(data.items(),scopes,write));
            summary = (write ? "执行结束" : "预检完成") + "，共检查 " + (data.items().size()+data.files().size()) + " 项，请查看明细";
        } catch (Peer.Rejected e) { summary = "主站返回 HTTP " + e.code + "，请检查授权和导出开关"; }
        catch (Exception e) {
            log.warn("Site sync stopped ({})",e.getClass().getSimpleName());
            summary = write ? "执行中断，可能已部分写入，请再次预检" : "预检失败，请检查连接、版本和清单大小";
        } finally {
            synchronized(this) {
                running = false;
                var lines = new ArrayList<>(details.stream().limit(100).map(s -> s.substring(0,Math.min(180,s.length()))).toList());
                if (details.size()>100) lines.add("仅显示前 100 条，共 " + details.size() + " 条");
                history.addFirst(new Entry(Instant.now().toString(),mode,summary,lines));
                while (history.size()>8) history.removeLast();
                try { if (worker != null) persist(options); }
                catch (Exception e) { log.warn("Cannot persist sync history"); }
                schedule();
            }
        }
    }
    private void checkExport() {
        if (!exporting) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    Manifest manifest(List<String> requested) {
        checkExport();
        var selected = new Options(false,5,new HashSet<>(requested)).scopes();
        return new Manifest(1,selected,selected.equals(Set.of("attachments")) ? List.of() : resources.export(selected),
            selected.contains("attachments") ? media.export() : List.of());
    }
    byte[] file(String id) { checkExport(); return media.read(Peer.safeId(id)); }
}

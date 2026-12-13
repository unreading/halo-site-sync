package run.sitesync;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.*;

/** The trusted origin is supplied by the operator, never taken from a request or manifest. */
final class Peer {
    private static final String PREFIX = "/apis/" + SiteApi.VERSION;
    final String origin;
    private final String token;
    Peer(String url, String credential) {
        URI u = URI.create(url.strip());
        if (!"https".equals(u.getScheme()) || u.getHost() == null || u.getRawUserInfo() != null
            || u.getQuery() != null || u.getFragment() != null || !Set.of("", "/").contains(u.getPath())
            || credential == null || credential.isBlank() || credential.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException();
        }
        origin = "https://" + u.getRawAuthority();
        token = credential;
    }
    static Peer environment() {
        var url = System.getenv("HALO_SYNC_SOURCE");
        try { return url == null ? null : new Peer(url, System.getenv("HALO_SYNC_TOKEN")); }
        catch (IllegalArgumentException badConfiguration) { return null; }
    }
    static String safeId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,252}")) throw new IllegalArgumentException();
        return id;
    }
    static HttpClient http() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    }
    SyncService.Manifest load(HttpClient client, Set<String> scopes) throws Exception {
        var raw = get(client, "/manifest?scopes=" + String.join(",",scopes), "application/json", 24 << 20);
        var result = new ObjectMapper().readValue(raw, SyncService.Manifest.class);
        if (result.protocol() != 1 || !scopes.equals(result.scopes()) || result.items() == null
            || result.files() == null) throw new IOException();
        return result;
    }
    byte[] file(HttpClient client, String id) {
        try { return get(client,"/media/" + safeId(id),"application/octet-stream",16 << 20); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new CancellationException(); }
        catch (IOException e) { throw new IllegalStateException("附件下载失败"); }
    }
    static class Rejected extends IOException {
        final int code;
        Rejected(int code) { this.code = code; }
    }
    private byte[] get(HttpClient client,String path,String mime,int max) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(origin + PREFIX + path)).timeout(Duration.ofSeconds(45))
            .header("Authorization", "Bearer " + token).header("Accept", mime).GET().build();
        var response = client.send(request,HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = response.body()) {
            if (response.statusCode() != 200) throw new Rejected(response.statusCode());
            if (!response.headers().firstValue("Content-Type").orElse("").split(";")[0].equalsIgnoreCase(mime))
                throw new IOException();
            try (var reader = Executors.newVirtualThreadPerTaskExecutor()) {
                var task = reader.submit(() -> stream.readNBytes(max + 1));
                try {
                    var bytes = task.get(60,TimeUnit.SECONDS);
                    if (bytes.length > max) throw new IOException();
                    return bytes;
                } catch (TimeoutException | ExecutionException error) {
                    throw new IOException();
                } finally { if (!task.isDone()) { task.cancel(true); stream.close(); } }
            }
        }
    }
}

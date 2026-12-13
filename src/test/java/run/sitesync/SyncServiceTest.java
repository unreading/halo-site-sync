package run.sitesync;

import java.util.Set;
import java.nio.file.Path;
import java.net.http.*;
import java.io.*;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.ExtensionClient;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SyncServiceTest {
    @Test void trustedOriginOnly() {
        for (String u : List.of("http://a.example", "https://user@a.example", "https://a.example/x",
                "https://a.example?x", "https://a.example/#x"))
            assertThrows(IllegalArgumentException.class, () -> new Peer(u,"demo"));
        assertThrows(IllegalArgumentException.class, () -> new Peer("https://a.example", "x\ny"));
        assertEquals("https://a.example",new Peer("https://a.example/", "demo").origin);
    }
    @Test void attachmentIdentifiers() {
        for (String id : List.of("../f", "a%2fb", "x?y", "a\\b", ""))
            assertThrows(IllegalArgumentException.class, () -> Peer.safeId(id));
    }
    @Test void allowedScopesAndIntervals() {
        for (int minutes : new int[]{4,1441})
            assertThrows(IllegalArgumentException.class, () -> new SyncService.Options(true,minutes,Set.of("content")));
        assertThrows(IllegalArgumentException.class, () -> new SyncService.Options(true,5,Set.of("users")));
        assertThrows(IllegalArgumentException.class, () -> new SyncService.Options(true,5,Set.of()));
        assertEquals(1440,new SyncService.Options(true,1440,SyncService.ALLOWED).minutes());
    }
    @Test void anonymousDenied() {
        var error = assertThrows(ResponseStatusException.class, () -> SiteApi.call(null, () -> fail()).block());
        assertEquals(401,error.getStatusCode().value());
    }
    @Test void defaultManual(@TempDir Path dir) {
        var service = new SyncService(mock(ExtensionClient.class),dir.toString());
        service.start();
        try {
            assertFalse(service.status().automatic());
            assertEquals(Set.of("content"),service.status().scopes());
        } finally { service.stop(); }
    }
    @Test @SuppressWarnings("unchecked") void manifestScopeMustMatch() throws Exception {
        var client = mock(HttpClient.class);
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(client.send(any(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenReturn(response);
        when(response.statusCode()).thenReturn(200);
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Content-Type",List.of("application/json")),(k,v)->true));
        when(response.body()).thenAnswer(i -> new ByteArrayInputStream("{\"protocol\":1,\"scopes\":[\"content\"],\"items\":[],\"files\":[]}".getBytes()));
        var peer = new Peer("https://a.example","demo");
        assertEquals(1,peer.load(client,Set.of("content")).protocol());
        assertThrows(IOException.class, () -> peer.load(client,Set.of("settings")));
        when(response.statusCode()).thenReturn(403);
        assertThrows(Peer.Rejected.class, () -> peer.load(client,Set.of("content")));
    }
}

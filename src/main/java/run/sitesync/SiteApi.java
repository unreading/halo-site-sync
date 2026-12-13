package run.sitesync;

import java.security.Principal;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.plugin.ApiVersion;

@RestController
@ApiVersion(SiteApi.VERSION)
public class SiteApi {
    static final String VERSION = "console.api.site-sync.halo.run/v1alpha1";
    private final SyncService service;
    public SiteApi(SyncService service) { this.service = service; }

    // Halo RBAC grants the export routes separately from the target's write routes.
    static <T> Mono<T> call(Principal user, Callable<T> action) {
        if (!(user instanceof Authentication auth) || !auth.isAuthenticated()
            || auth instanceof AnonymousAuthenticationToken) {
            return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        }
        return Mono.fromCallable(action).subscribeOn(Schedulers.boundedElastic())
            .onErrorMap(IllegalArgumentException.class, e -> new ResponseStatusException(HttpStatus.BAD_REQUEST));
    }
    @GetMapping("/status")
    public Mono<SyncService.Status> status(Principal user) { return call(user, service::status); }
    @PostMapping("/settings")
    public Mono<SyncService.Status> settings(@RequestBody SyncService.Options options, Principal user) {
        return call(user, () -> service.save(options));
    }
    @PostMapping("/preview")
    public Mono<SyncService.Status> preview(Principal user) { return call(user, () -> service.submit("preview")); }
    @PostMapping("/sync")
    public Mono<SyncService.Status> sync(Principal user) { return call(user, () -> service.submit("sync")); }
    @GetMapping("/manifest")
    public Mono<SyncService.Manifest> manifest(@RequestParam("scopes") String scopes, Principal user,
                                             ServerHttpResponse response) {
        response.getHeaders().setCacheControl("private, no-store");
        return call(user, () -> service.manifest(Arrays.asList(scopes.split(","))));
    }
    @GetMapping(value="/media/{id}", produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public Mono<byte[]> media(@PathVariable("id") String id, Principal user, ServerHttpResponse response) {
        response.getHeaders().setCacheControl("private, no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
        return call(user, () -> service.file(id));
    }
}

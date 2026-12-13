package run.sitesync;

import org.springframework.stereotype.Component;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

@Component
public class SitePlugin extends BasePlugin {
    private final SyncService service;
    public SitePlugin(PluginContext context, SyncService service) {
        super(context);
        this.service = service;
    }
    @Override public void start() { service.start(); }
    @Override public void stop() { service.stop(); }
}

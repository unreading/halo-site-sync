import { IconExchange } from "@halo-dev/components";
import { definePlugin } from "@halo-dev/ui-shared";
import { markRaw } from "vue";
import SyncPage from "./SyncPage.vue";

const title = "站点同步";

export default definePlugin({
  routes: [{
    parentName: "Root",
    route: {
      name: "HaloSiteSync",
      path: "/site-sync",
      component: SyncPage,
      meta: {
        title,
        searchable: true,
        permissions: ["plugin:halo-site-sync:manage"],
        menu: { name: title, group: "system", icon: markRaw(IconExchange), priority: 80, mobile: true },
      },
    },
  }],
});

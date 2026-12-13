<script setup lang="ts">
import { Dialog, IconExchange, IconHistoryLine, IconRefreshLine, IconServerLine, Toast, VButton, VCard, VPageHeader } from "@halo-dev/components";
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { feedback, request, type Action, type Settings, type Status } from "./client";

const scopes = [
  { id: "content", name: "文章与页面", hint: "含草稿、私密内容、分类、标签与历史快照" },
  { id: "moments", name: "瞬间", hint: "主站的瞬间内容" },
  { id: "menus", name: "菜单", hint: "导航菜单与菜单项" },
  { id: "settings", name: "站点设置", hint: "仅限白名单内的基础与主题配置" },
  { id: "attachments", name: "本地附件", hint: "默认本地策略，单张不超过 16 MiB 的 JPEG、PNG、GIF、WebP" },
];
const modes: Record<string, string> = { preview: "预览", sync: "手动同步", auto: "自动同步" };
const status = ref<Status>();
const draft = ref<Settings>({ automatic: false, minutes: 60, scopes: [] });
const pending = ref<Action>();
const error = ref("");
const controller = new AbortController();
let timer: number | undefined;

function signature(value: Settings) {
  return JSON.stringify([value.automatic, value.minutes, [...value.scopes].sort()]);
}
const dirty = computed(() => status.value && signature(status.value) !== signature(draft.value));
const invalid = computed(() => {
  const { minutes, scopes } = draft.value;
  if (!scopes.length) return "请至少选择一项同步内容。";
  if (!Number.isInteger(minutes) || minutes < 5 || minutes > 1440) return "间隔须为 5 到 1440 之间的整数。";
  return "";
});
const locked = computed(() => !!pending.value || !status.value?.configured || status.value.running);
const disabled = computed(() => locked.value || !!dirty.value || !!invalid.value || !!error.value);

function reset() {
  if (!status.value) return;
  const { automatic, minutes, scopes } = status.value;
  draft.value = { automatic, minutes, scopes: [...scopes] };
}

async function execute(action: Action) {
  if (pending.value || controller.signal.aborted) return;
  if ((action === "sync" || action === "preview") && disabled.value) return;
  if (action === "settings" && (locked.value || invalid.value || !dirty.value)) return;
  window.clearTimeout(timer);
  pending.value = action;
  try {
    const result = await request(action, controller.signal, draft.value);
    const preserveDraft = action !== "settings" && dirty.value;
    status.value = result;
    if (!preserveDraft) reset();
    error.value = "";
    if (action === "settings") Toast.success("同步设置已保存");
  } catch (cause) {
    if (!controller.signal.aborted) error.value = feedback(cause);
  } finally {
    pending.value = undefined;
    if (!controller.signal.aborted && status.value) {
      const delay = status.value.running ? (error.value ? 6000 : 2000) : 30000;
      timer = window.setTimeout(() => execute("status"), delay);
    }
  }
}
function confirmSync() {
  const selection = scopes.filter(s => draft.value.scopes.includes(s.id)).map(s => s.name).join("、");
  const original = signature(draft.value);
  Dialog.warning({
    title: "立即从主站同步？",
    description: `将写入当前站点的${selection}。如遇冲突将跳过，不会删除现有数据。`,
    confirmText: "开始同步", cancelText: "取消", showCancel: true, confirmType: "primary",
    onConfirm: () => {
      if (disabled.value || original !== signature(draft.value)) {
        Toast.warning("站点状态已变化，请重新确认。");
        return;
      }
      void execute("sync");
    },
  });
}
function formatTime(value: string) {
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString("zh-CN", { hour12: false });
}
const destination = window.location.host;
onMounted(() => execute("status"));
onBeforeUnmount(() => {
  controller.abort();
  window.clearTimeout(timer);
});
</script>

<template>
  <VPageHeader title="站点同步">
    <template #icon><IconExchange /></template>
    <template #actions>
      <VButton size="sm" :disabled="!!pending" @click="execute('status')">
        <template #icon><IconRefreshLine /></template>刷新状态
      </VButton>
    </template>
  </VPageHeader>
  <div class="site-sync">
    <div v-if="error" role="alert" class="error bar">
      {{ error }}<VButton size="xs" :disabled="!!pending" @click="execute('status')">重新读取</VButton>
    </div>
    <p v-if="!status && !error" class="empty" role="status">正在读取同步状态…</p>
    <template v-if="status">
      <VCard>
        <div class="pad">
          <div class="bar">
            <h2><IconServerLine />同步方向</h2>
            <span role="status" class="badge" :class="{ active: status.running, ready: status.configured && !status.running }">
              {{ status.running ? '任务进行中' : status.configured ? '已配置' : '待配置' }}
            </span>
          </div>
          <div class="path">
            <div><small>主站</small><strong>{{ status.source || '尚未设置主站地址' }}</strong></div>
            <svg viewBox="0 0 96 16" fill="none" stroke="currentColor" stroke-width="1.6" aria-label="拉取到" role="img"><path d="M0 8H94m-7-7 7 7-7 7"/></svg>
            <div><small>当前站点</small><strong>{{ destination }}</strong></div>
          </div>
          <div v-if="!status.configured" class="setup">
            <strong>请在服务器上配置环境变量</strong>
            <p>主站设置 <code>HALO_SYNC_EXPORT=true</code>，开启同步导出。</p>
            <p>仅在副站设置 <code>HALO_SYNC_SOURCE</code>（主站地址）和 <code>HALO_SYNC_TOKEN</code>（主站个人访问令牌）。令牌可使用专属只读角色「读取同步源」，无需完整管理员权限。</p>
            <p>重启对应服务后，点击「刷新状态」。</p>
          </div>
          <div class="bar">
            <p>预览只记录检查结果。同步跳过冲突，不执行删除。请先备份，确认两站访问权限一致。</p>
            <div class="buttons">
              <VButton size="sm" :disabled="disabled" :loading="pending === 'preview'" @click="execute('preview')">预览变更</VButton>
              <VButton size="sm" type="primary" :disabled="disabled" :loading="pending === 'sync'" @click="confirmSync">立即同步</VButton>
            </div>
          </div>
        </div>
      </VCard>
      <div class="columns">
        <VCard>
          <div class="pad">
            <div class="bar"><h2>同步范围</h2><small>已选 {{ draft.scopes.length }} / {{ scopes.length }}</small></div>
            <fieldset :disabled="locked" aria-label="同步范围">
              <label v-for="item in scopes" :key="item.id" class="option">
                <input v-model="draft.scopes" type="checkbox" :value="item.id" />
                <span><strong>{{ item.name }}</strong><small>{{ item.hint }}</small></span>
              </label>
            </fieldset>
            <div class="schedule">
              <label class="bar"><strong>自动同步</strong><input v-model="draft.automatic" role="switch" class="switch" type="checkbox" :disabled="locked" /></label>
              <label v-if="draft.automatic || invalid && draft.scopes.length" class="interval">每 <input v-model.number="draft.minutes" type="number" min="5" max="1440" step="1" aria-label="同步间隔（分钟）" :disabled="locked" /> 分钟拉取一次 <small>5–1440 分钟</small></label>
            </div>
            <div class="bar">
              <small role="status" :class="{ danger: invalid }">{{ invalid || (dirty ? '请先保存或撤销更改' : '预览和同步共用此范围') }}</small>
              <div class="buttons">
                <VButton v-if="dirty" size="sm" :disabled="locked" @click="reset">撤销</VButton>
                <VButton size="sm" type="secondary" :loading="pending === 'settings'" :disabled="locked || !dirty || !!invalid" @click="execute('settings')">保存设置</VButton>
              </div>
            </div>
          </div>
        </VCard>
        <VCard>
          <div class="bar pad"><h2><IconHistoryLine />运行记录</h2><small>最近 8 次 · 本地时间</small></div>
          <p v-if="status.running" role="status" class="working"><IconRefreshLine />任务正在运行，完成后自动更新记录。</p>
          <div v-if="!status.history.length && !status.running" class="empty">
            <IconHistoryLine /><strong>暂无运行记录</strong><p>首次预览后，可在这里查看变更明细。</p>
          </div>
          <div class="history">
            <details v-for="entry in status.history" :key="entry.time + entry.mode">
              <summary>
                <div class="bar"><span class="tag" :class="{ preview: entry.mode === 'preview' }">{{ modes[entry.mode] || entry.mode }}</span><time :datetime="entry.time">{{ formatTime(entry.time) }}</time></div>
                <p>{{ entry.summary }}</p>
                <small>查看明细</small>
              </summary>
              <ul v-if="entry.details.length"><li v-for="(line,index) in entry.details" :key="index">{{ line }}</li></ul>
              <p v-else>没有更多明细。</p>
            </details>
          </div>
        </VCard>
      </div>
    </template>
  </div>
</template>

<style scoped>
.site-sync { --line: #e6eaf0; --muted: #58677b; display: grid; gap: 1rem; margin: 0 1rem 1.5rem; color: #1e293b; font-size: .875rem; line-height: 1.6; overflow-wrap: anywhere; }
.columns { display: grid; grid-template-columns: minmax(21rem, 2fr) minmax(0, 3fr); gap: 1rem; align-items: start; }
.pad { padding: 1.25rem; }
.bar, .buttons, h2, .working, .interval { display: flex; align-items: center; flex-wrap: wrap; gap: .625rem; }
.bar { justify-content: space-between; }
h2 { font-size: 1rem; font-weight: 600; }
h2 svg { color: var(--muted); font-size: 1.15rem; }
strong { font-weight: 550; }
small, time, p { color: var(--muted); }
small, time { display: block; font-size: .78rem; }
time { font-variant-numeric: tabular-nums; }
.badge, .tag { padding: .15rem .6rem; font-size: .75rem; background: #f1f5f9; color: #475569; border-radius: .35rem; }
.badge { border-radius: 1rem; display: flex; align-items: center; gap: .4rem; }
.badge::before { content: ''; width: .42rem; height: .42rem; background: currentColor; border-radius: 50%; }
.ready { background: #e7f7ef; color: #116546; }
.active, .working, .preview { color: #2457a5; background: #edf5ff; }
.path { display: grid; grid-template-columns: minmax(0,1fr) 10% minmax(0,1fr); align-items: center; gap: 5%; margin: 1rem 0; padding: 1rem 1.25rem; background: #f7f9fc; border-radius: .6rem; }
.path svg { width: 100%; color: #8594aa; }
.path strong { font-size: 1rem; }
.setup, .error { padding: .875rem 1rem; border-radius: .5rem; }
.setup { margin-bottom: 1rem; background: #fffaeb; color: #75440e; }
.setup p { margin-top: .25rem; color: inherit; }
code { font-size: .8rem; font-weight: 600; }
.error { background: #fef2f2; }
.error, .danger { color: #ac2929; }
fieldset { margin: .5rem 0; min-width: 0; }
.option { display: flex; align-items: center; gap: .85rem; padding: .55rem .25rem; cursor: pointer; }
.option:hover { background: #f8fafc; }
input[type=checkbox] { width: 1rem; height: 1rem; accent-color: #235fba; cursor: pointer; }
input:disabled { opacity: .6; cursor: not-allowed; }
.schedule { padding: 1rem 0; border-block: 1px solid var(--line); margin-bottom: 1rem; }
input.switch { appearance: none; background: #94a3b8; width: 2.25rem; height: 1.25rem; border-radius: 1rem; border: 0; padding: .15rem; }
.switch::before { display: block; content: ''; border-radius: 100%; width: .95rem; height: .95rem; background: white; }
input.switch:checked { background: #235fba; }
.switch:checked::before { transform: translateX(1rem); }
.interval { margin-top: .75rem; }
.interval input { width: 5rem; padding: .25rem .5rem; border: 1px solid #cbd5e1; border-radius: .375rem; }
.working { padding: .75rem 1.25rem; }
.empty { text-align: center; padding: 3rem 1rem 4rem; }
.empty svg { margin: 0 auto 1rem; color: #94a3b8; font-size: 2rem; }
.empty p { margin-top: .35rem; }
.history { max-height: 38rem; overflow: auto; }
details { padding: 1rem 1.25rem; border-top: 1px solid var(--line); }
summary { cursor: pointer; list-style: none; }
summary p { margin: .5rem 0; color: #26364e; white-space: pre-wrap; }
summary small::before { content: '▸'; margin-right: .4rem; }
details[open] small::before { content: '▾'; }
ul, details > p { margin-top: .75rem; padding: .75rem; background: #f8fafc; font-size: .8rem; border-radius: .5rem; white-space: pre-wrap; }
li + li { border-top: 1px solid var(--line); margin-top: .4rem; padding-top: .4rem; }
@media (max-width: 850px) { .columns { grid-template-columns: minmax(0,1fr); } }
@media (max-width: 560px) {
  .site-sync { margin-inline: .5rem; }
  .pad, details { padding: 1rem; }
  .path { grid-template-columns: 1fr; gap: .5rem; }
  .path svg { width: 1.75rem; height: 1.75rem; transform: rotate(90deg); }
}
</style>

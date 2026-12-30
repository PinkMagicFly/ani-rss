<template>
  <el-dialog v-model="dialogVisible" append-to-body width="min(96vw, 1440px)" top="5vh" title="主备源预览">
    <div class="preview" v-loading="loading">
      <el-alert v-if="readonly" title="手动恢复期间仅供预览，暂停修改禁令和缓存" :closable="false"/>
      <div class="sources">
        <div class="source" v-for="s in data.sources" :key="s.sourceId">
          <el-tag size="small" :type="s.master ? 'primary' : 'info'">{{ s.master ? '主源' : '备源' }}</el-tag>
          <strong>{{ s.label }}</strong>
          <span :class="{error: s.status === 'ERROR'}">{{ sourceText(s) }}</span>
          <span v-if="s.autoDownload === false" class="muted">不自动投递</span>
          <el-button v-if="s.status === 'ERROR'" link type="primary" @click="load(s.sourceId)">重试</el-button>
        </div>
      </div>
      <el-alert v-if="error" :title="error" type="error" :closable="false"/>
      <div class="tools">
        <el-select v-model="sourceSelect" aria-label="来源" placeholder="所有来源" class="filter">
          <el-option label="所有来源" value=""/>
          <el-option v-for="s in data.sources" :key="s.sourceId" :label="s.label" :value="s.sourceId"/>
        </el-select>
        <el-select v-model="status" aria-label="状态" class="filter">
          <el-option v-for="(_, name) in filters" :key="name" :label="name" :value="name"/>
        </el-select>
        <el-input :model-value="data.downloadPath" readonly aria-label="下载路径" class="path"/>
        <el-button @click="load()" :disabled="loading" text bg>刷新</el-button>
      </div>
      <div class="tools">
        <span>共 {{ showItems.length }} 行 · 已选 {{ hashes.length }} 种 / {{ episodes.size }} 集</span>
        <el-button text bg type="warning" :disabled="readonly || !selected.length || loading" @click="changeRules('TORRENT', 'BAN')">禁止种子</el-button>
        <el-button text bg :disabled="readonly || !selected.length || loading" @click="changeRules('TORRENT', 'ALLOW')">允许种子</el-button>
        <el-button text bg type="warning" :disabled="readonly || !selected.length || loading" @click="changeRules('EPISODE', 'BAN')">禁止整集</el-button>
        <el-button text bg :disabled="readonly || !selected.length || loading" @click="changeRules('EPISODE', 'ALLOW')">允许整集</el-button>
        <popconfirm :key="cacheHashes.join(',')" @confirm="delTorrent"
                    :title="`删除 ${cacheHashes.length} 个种子缓存？保留禁令和处理标记。`">
          <template #reference>
            <el-button text bg type="danger" :disabled="readonly || loading || !cacheHashes.length">删除缓存</el-button>
          </template>
        </popconfirm>
      </div>
      <el-table :data="showItems" row-key="rowId" size="small" stripe scrollbar-always-on
                max-height="48vh" :empty-text="loading ? '正在读取来源' : '没有符合条件的条目'">
        <el-table-column fixed width="44" align="center">
          <template #header>
            <el-checkbox aria-label="选择所有可见行" :disabled="!showItems.length"
                         :model-value="!!selected.length && selected.length === showItems.length"
                         :indeterminate="!!selected.length && selected.length < showItems.length"
                         @change="toggleAll"/>
          </template>
          <template #default="{row}">
            <el-checkbox :aria-label="'选择 ' + row.title" :model-value="selection.has(row.rowId)"
                         @change="value => toggle(row, value)"/>
          </template>
        </el-table-column>
        <el-table-column label="逻辑集" width="86" fixed>
          <template #default="{row}">{{ row.episodeType ? row.episodeType + ' ' + row.sourceEpisode : row.logicalEpisode }}</template>
        </el-table-column>
        <el-table-column label="来源" width="140">
          <template #default="{row}">
            {{ row.master ? '主' : '备' }} · {{ labels.get(row.sourceId) || row.subgroup }}
            <el-tag v-if="duplicates.has(group(row))" size="small" type="info">同种</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="原集 / 命名 / 标记" width="136">
          <template #default="{row}">{{ row.sourceEpisode ?? '—' }} / {{ row.episode }} / {{ row.markerEpisode ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="禁下" width="128">
          <template #default="{row}">
            <el-tag v-if="blocked(row)" type="danger" size="small">整集</el-tag>
            <el-tag v-if="row.torrentBanned" type="warning" size="small">单种</el-tag>
            <div v-if="row.skipReason" class="error">{{ row.skipReason }}</div>
            <span v-else-if="blocked(row) || row.torrentBanned">
              {{ ['ACCEPTED', 'SUCCEEDED', 'UNKNOWN', 'INTENT'].includes(row.qbStatus) ? '禁止再投' : '已跳过' }}
            </span>
            <span v-else>无</span>
          </template>
        </el-table-column>
        <el-table-column label="本地证据" width="152">
          <template #default="{row}">
            <span v-if="row.diskFile == null">{{ row.local ? '旧版记录' : '未知' }}</span>
            <template v-else>
              <div>视频 {{ flag(row.diskFile) }} · 缓存 {{ flag(row.cached) }}</div>
              <div>处理标记 {{ flag(row.historyMarker) }}</div>
            </template>
          </template>
        </el-table-column>
        <el-table-column label="qB / 上传" width="150">
          <template #default="{row}">{{ qbState(row.qbStatus) }} / {{ states[row.uploadStatus] || '未知' }}</template>
        </el-table-column>
        <el-table-column label="字幕组" prop="subgroup" width="108"/>
        <el-table-column label="标题" prop="title" min-width="310"/>
        <el-table-column label="重命名" prop="reName" min-width="240"/>
        <el-table-column label="大小" prop="size" width="104"/>
        <el-table-column label="发布时间" prop="pubDate" width="150"/>
        <el-table-column label="InfoHash" prop="infoHash" min-width="220"/>
        <el-table-column label="种子" width="68">
          <template #default="{row}"><el-button link type="primary" :disabled="!row.torrent" @click="copy(row.torrent)">复制</el-button></template>
        </el-table-column>
      </el-table>
      <span class="muted" v-if="hasPlaceholders">模板中的占位符缺少本地资料，预览时保留原文。</span>
      <el-alert v-if="data.omitList.length" type="warning" :closable="false"
                :title="'缺少集数 ' + data.omitList.slice(0, 10).join('、')"/>
      <div class="tools footer">
        <span class="muted">
          {{ props.ani.formBatch ? '禁令独立保存，关闭编辑不撤销。' : '禁令随新订阅保存，取消草稿即放弃。' }}
          同种跨源联动，整集按逻辑集号生效。解除一种限制会保留另一种。已提交任务不会被删除。
        </span>
        <el-button text bg @click="dialogVisible = false">关闭</el-button>
      </div>
    </div>
  </el-dialog>
</template>

<script setup>
import {computed, ref, watch} from 'vue'
import {ElMessage} from 'element-plus'
import Popconfirm from '@/other/Popconfirm.vue'
import * as http from '@/js/http.js'

const props = defineProps(['ani', 'readonly'])
const empty = () => ({downloadPath: '', sources: [], items: [], omitList: []})
const data = ref(empty())
const dialogVisible = ref(false)
const loading = ref(false)
const error = ref('')
const sourceSelect = ref('')
const status = ref('所有状态')
const selection = ref(new Set())
let sequence = 0

const states = {READY: '待处理', CLAIMED: '已领取', INTENT: '待确认', UNKNOWN: '待确认', ACCEPTED: '已接单',
  SUCCEEDED: '已完成', PARTIAL: '部分完成', FAILED: '复制失败', PENDING: '待完成', CANCELLED: '已取消', NONE: '无记录'}
const qbState = state => ['UNKNOWN', 'INTENT'].includes(state) ? '提交待确认'
    : state === 'ACCEPTED' ? '已提交' : states[state] || '未知'
const flag = value => value == null ? '未知' : value ? '有' : '无'
function sourceText(source) {
  if (source.status === 'ERROR') return source.error || '请求失败'
  if (source.status === 'EMPTY') return '空源'
  if (source.status === 'FILTERED') return '全部被过滤'
  return source.count + ' 条'
}
const hasPlaceholders = computed(() => data.value.downloadPath?.includes('${') ||
    data.value.items.some(row => row.reName?.includes('${')))
const labels = computed(() => new Map(data.value.sources.map(s => [s.sourceId, s.label])))
const reliableHash = row => /^(?:[a-f0-9]{40}|[a-f0-9]{64})$/i.test(row.infoHash)
const group = row => row.logicalEpisode + '/' + row.infoHash?.toLowerCase()
const duplicates = computed(() => {
  const seen = new Set(), repeated = new Set()
  for (const row of data.value.items) {
    if (!reliableHash(row)) continue
    const key = group(row)
    if (seen.has(key)) repeated.add(key)
    seen.add(key)
  }
  return repeated
})
const blocked = row => row.episodeBanned
const filters = {
  '所有状态': () => true,
  '已禁下': row => blocked(row) || row.torrentBanned,
  '不自动投递': row => row.autoDownload === false,
  '待补集': row => !row.episodeType && data.value.omitList.includes(row.logicalEpisode ?? row.episode),
  '整集禁下': blocked,
  '单种禁下': row => row.torrentBanned,
  '有视频': row => row.diskFile,
  '无视频': row => row.diskFile === false,
  '有种子缓存': row => row.cached,
  '有处理标记': row => row.historyMarker,
  'qB 已接单': row => ['ACCEPTED', 'SUCCEEDED'].includes(row.qbStatus),
  '上传已完成': row => row.uploadStatus === 'SUCCEEDED',
  '同种': row => duplicates.value.has(group(row))
}
const showItems = computed(() => data.value.items.filter(row =>
    (!sourceSelect.value || row.sourceId === sourceSelect.value) && filters[status.value](row)))
const selected = computed(() => showItems.value.filter(row => selection.value.has(row.rowId)))
const episodes = computed(() => new Set(selected.value.map(row =>
    row.episodeType ? row.episodeType + '/' + row.sourceEpisode : row.logicalEpisode)))
const hashes = computed(() => [...new Set(selected.value.map(row => row.infoHash || row.torrent))])
const cacheHashes = computed(() => [...new Set(selected.value.filter(row => row.cached && row.infoHash &&
    !row.infoHash.includes(',')).map(row => row.infoHash))])

function toggle(row, value) {
  if (value) selection.value.add(row.rowId)
  else selection.value.delete(row.rowId)
}
function toggleAll(value) {
  selection.value = new Set(value ? showItems.value.map(row => row.rowId) : [])
}
watch(showItems, rows => {
  const visible = new Set(rows.map(row => row.rowId))
  for (const id of selection.value) if (!visible.has(id)) selection.value.delete(id)
}, {flush: 'sync'})

function reset() {
  sequence++
  loading.value = false
  error.value = ''
  selection.value.clear()
  sourceSelect.value = ''
  status.value = '所有状态'
  data.value = empty()
}
function show() {
  reset()
  dialogVisible.value = true
  return load()
}
watch(dialogVisible, open => { if (!open) reset() }, {flush: 'sync'})
watch(() => [props.ani, props.ani?.id], () => {
  if (dialogVisible.value) show()
}, {flush: 'sync'})

function normalize(response, sourceId) {
  const result = {...empty(), ...response}
  // Pre-03 responses only contain the main feed. Never infer a cache from local.
  result.items = result.items.map(row => ({
    ...row, master: row.master ?? true, sourceId: row.sourceId || 'main',
    logicalEpisode: row.logicalEpisode ?? row.episode,
    rowId: row.rowId || JSON.stringify([row.sourceId || 'main', row.infoHash, row.episode, row.torrent, row.title])
  }))
  if (!result.sources?.length) {
    result.sources = [{sourceId: 'main', master: true, label: '主源', count: result.items.length}]
  }
  if (sourceId) {
    const next = result.sources.find(s => s.sourceId === sourceId)
    if (!next) throw new Error('来源已变更')
    result.sources = data.value.sources.map(s => s.sourceId === sourceId ? next : s)
    result.items = data.value.items.filter(r => r.sourceId !== sourceId)
        .concat(result.items.filter(r => r.sourceId === sourceId))
  }
  const order = new Map(result.sources.map((s, index) => [s.sourceId, index]))
  const banned = new Set(result.items.filter(row => row.torrentBanned && reliableHash(row))
      .map(row => row.infoHash.toLowerCase()))
  result.items = result.items.map(row => banned.has(row.infoHash?.toLowerCase()) ? {...row, torrentBanned: true} : row)
  result.items.sort((a, b) => a.logicalEpisode - b.logicalEpisode || Number(b.master) - Number(a.master)
      || order.get(a.sourceId) - order.get(b.sourceId)
      || (a.rowId < b.rowId ? -1 : a.rowId > b.rowId ? 1 : 0))
  return result
}

async function load(sourceId) {
  if (loading.value) return
  const request = ++sequence
  loading.value = true
  error.value = ''
  selection.value.clear()
  try {
    const response = await http.previewAni(props.ani, sourceId)
    if (request !== sequence) return
    data.value = normalize(response.data, sourceId)
    if (props.ani.formBatch && response.data.rules) {
      if (props.ani.ruleRevision !== response.data.rules.ruleRevision) error.value = '禁令已变更，已加载最新规则，请核对后操作'
      Object.assign(props.ani, response.data.rules)
      reflectRules(props.ani)
    }
    if (!labels.value.has(sourceSelect.value)) sourceSelect.value = ''
  } catch {
    if (request === sequence) error.value = '预览加载失败，请重试'
  } finally {
    if (request === sequence) loading.value = false
  }
}

async function delTorrent() {
  if (props.readonly || loading.value || !cacheHashes.value.length || !props.ani.id) return
  const request = ++sequence
  loading.value = true
  try {
    const res = await http.deleteTorrent(props.ani.id, cacheHashes.value.join(','))
    if (request !== sequence) return
    ElMessage.success(res.message)
    loading.value = false
    await load()
  } catch {
    if (request === sequence) error.value = '缓存删除失败，请重试'
  } finally {
    if (request === sequence) loading.value = false
  }
}

const aliases = row => [row.entryId, row.torrent].filter(Boolean)
const matches = (ban, target) => target.infoHash && reliableHash(ban)
    ? target.infoHash === ban.infoHash.toLowerCase()
    : target.aliases.some(alias => ban.aliases?.includes(alias))
const legacyMatch = (number, row, rules) => number === row.episode ||
    (rules.legacyOffsets || [0]).some(offset => number + offset === row.logicalEpisode)
const target = row => ({infoHash: reliableHash(row) ? row.infoHash.toLowerCase() : null, aliases: aliases(row)})

function reflectRules(rules, submitted) {
  const bans = rules.torrentBans || []
  const unknown = bans.some(ban => !reliableHash(ban))
  const linked = new Set()
  for (const row of data.value.items) {
    row.episodeBanned = !row.episodeType && (rules.episodeBans?.includes(row.logicalEpisode) ||
        (rules.notDownload || []).some(number => legacyMatch(number, row, rules)))
    row.torrentBanned = bans.some(ban => matches(ban, target(row)))
    if (row.torrentBanned && reliableHash(row)) linked.add(row.infoHash.toLowerCase())
    if (submitted) {
      const task = submitted.find(task => task.infoHash === row.infoHash?.toLowerCase())
      if (task) row.qbStatus = task.status
    }
  }
  for (const row of data.value.items) {
    if (linked.has(row.infoHash?.toLowerCase())) row.torrentBanned = true
    row.skipReason = row.episodeType ? '特殊集或合集，需核对文件归属' : row.episodeBanned && rules.notDownload?.length && rules.legacyOffsets?.length > 1
        ? '旧命名号对应多个逻辑集，请核对'
        : !row.torrentBanned && !row.episodeBanned && (unknown || !reliableHash(row)) ? '种子身份待核对' : ''
  }
}

function draftRules(ani, changes) {
  const rules = {notDownload: [...(ani.notDownload || [])], legacyOffsets: ani.legacyOffsets,
    episodeBans: [...(ani.episodeBans || [])], torrentBans: [...(ani.torrentBans || [])]}
  for (const change of changes) {
    const ban = change.action === 'BAN'
    if (change.scope === 'EPISODE') {
      if (ban) {
        if (!rules.episodeBans.includes(change.logicalEpisode)) rules.episodeBans.push(change.logicalEpisode)
      } else {
        rules.episodeBans = rules.episodeBans.filter(n => n !== change.logicalEpisode)
        rules.notDownload = rules.notDownload.filter(n => !legacyMatch(n, change, rules))
      }
    } else if (ban) {
      if (!rules.torrentBans.some(b => matches(b, change)))
        rules.torrentBans.push({infoHash: change.infoHash, aliases: change.aliases})
    } else rules.torrentBans = rules.torrentBans.filter(b => !matches(b, change))
  }
  return rules
}

async function changeRules(scope, action) {
  if (props.readonly || loading.value || !selected.value.length) return
  const ani = props.ani
  if (scope === 'EPISODE' && selected.value.some(row => row.episodeType)) {
    error.value = '特殊集或合集请按种子操作，以免修改同号正片'
    return
  }
  const changes = selected.value.map(row => ({scope, action, logicalEpisode: row.logicalEpisode,
    episode: row.episode, ...target(row)}))
  if (scope === 'TORRENT' && changes.some(c => !c.infoHash && !c.aliases.length)) {
    error.value = '缺少种子身份，请刷新来源后重试'
    return
  }
  error.value = ''
  if (!ani.formBatch) {
    Object.assign(ani, draftRules(ani, changes))
    reflectRules(ani)
    return
  }
  const request = ++sequence
  loading.value = true
  try {
    const response = await http.downloadRules({id: ani.id, formBatch: ani.formBatch,
      ruleRevision: ani.ruleRevision, changes})
    const {submitted, conflict, ...rules} = response.data
    if (request !== sequence) return
    if (!conflict && ani.ruleRevision !== rules.ruleRevision) {
      for (const row of data.value.items) {
        if (['READY', 'CLAIMED'].includes(row.qbStatus)) row.qbStatus = 'CANCELLED'
      }
    }
    Object.assign(ani, rules)
    window.$reLoadList?.()
    reflectRules(ani, submitted)
    if (conflict) {
      selection.value.clear()
      error.value = '禁令版本冲突，整批未保存。已刷新最新规则，请重新选择'
    } else {
      const related = submitted.filter(task => changes.some(c => scope === 'EPISODE'
          ? c.logicalEpisode === task.logicalEpisode : c.infoHash === task.infoHash))
      const pending = related.some(task => ['UNKNOWN', 'INTENT'].includes(task.status))
      ElMessage.success(pending ? '禁令已保存，已有提交待确认' : related.length
          ? '禁令已保存，已提交的任务保持不变' : '禁令已保存')
    }
  } catch {
    if (request === sequence) error.value = '禁令保存失败，已保留原状态。请刷新核对后重试'
  } finally {
    if (request === sequence) loading.value = false
  }
}
function copy(value) {
  const input = document.createElement('textarea')
  input.value = value
  input.style.position = 'fixed'
  input.style.opacity = '0'
  document.body.appendChild(input)
  input.select()
  const ok = document.execCommand('copy')
  input.remove()
  if (ok) ElMessage.success('已复制')
  else ElMessage.error('复制失败')
}
defineExpose({show})
</script>

<style scoped>
.preview { display: grid; gap: 12px; grid-template-columns: minmax(0, 1fr); }
.sources, .tools, .source { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.sources { max-height: 16vh; overflow: auto; }
.source { padding: 6px 10px; border-radius: 6px; background: var(--el-fill-color-light); overflow-wrap: anywhere; }
.muted { color: var(--el-text-color-secondary); }
.error { color: var(--el-color-danger); }
.filter { width: 152px; }
.path { flex: 1; min-width: 180px; }
.tools :deep(.el-button) { margin: 0; }
.footer { justify-content: space-between; }
.preview :deep(.cell) { overflow-wrap: anywhere; word-break: break-all; }
@media (max-width: 600px) {
  .filter { width: calc(50% - 4px); }
  .preview :deep(.el-table__cell .cell) { padding: 0 8px; }
  .tools { font-size: 12px; }
  .tools :deep(.el-button) { padding: 6px 8px; }
  .footer .muted { flex: 1; }
}
</style>

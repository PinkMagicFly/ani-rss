<template>
  <el-dialog v-model="dialogVisible" append-to-body width="min(96vw, 1440px)" top="5vh" title="主备源预览">
    <div class="preview" v-loading="loading">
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
        <el-button text bg :disabled="!selected.length" @click="allowDownload">允许整集</el-button>
        <el-button text bg :disabled="!selected.length" @click="notDownload">禁止整集</el-button>
        <popconfirm :key="cacheHashes.join(',')" @confirm="delTorrent"
                    :title="`删除 ${cacheHashes.length} 个种子缓存？保留禁令和处理标记。`">
          <template #reference>
            <el-button text bg type="danger" :disabled="!cacheHashes.length">删除缓存</el-button>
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
        <el-table-column label="逻辑集" prop="logicalEpisode" width="68" fixed/>
        <el-table-column label="来源" width="140">
          <template #default="{row}">
            {{ row.master ? '主' : '备' }} · {{ labels.get(row.sourceId) || row.subgroup }}
            <el-tag v-if="duplicates.has(group(row))" size="small" type="info">同种</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="原集 / 命名 / 标记" width="136">
          <template #default="{row}">{{ row.sourceEpisode ?? '—' }} / {{ row.episode }} / {{ row.markerEpisode ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="禁下" width="88">
          <template #default="{row}">
            <el-tag v-if="blocked(row)" type="danger" size="small">整集</el-tag>
            <el-tag v-if="row.torrentBanned" type="warning" size="small">单种</el-tag>
            <span v-if="!blocked(row) && !row.torrentBanned">{{ row.torrentBanned == null ? '—' : '无' }}</span>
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
          <template #default="{row}">{{ states[row.qbStatus] || '未知' }} / {{ states[row.uploadStatus] || '未知' }}</template>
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
        <span class="muted">整集操作按命名号修改草稿，保存订阅后生效。单种禁令保持不变。</span>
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

const props = defineProps(['ani'])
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
  SUCCEEDED: '已完成', PARTIAL: '部分完成', PENDING: '待完成', CANCELLED: '已取消', NONE: '无记录'}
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
const blocked = row => props.ani.notDownload?.includes(row.episode) ?? row.episodeBanned
const filters = {
  '所有状态': () => true,
  '已禁下': row => blocked(row) || row.torrentBanned,
  '不自动投递': row => row.autoDownload === false,
  '待补集': row => data.value.omitList.includes(row.markerEpisode ?? row.episode),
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
const episodes = computed(() => new Set(selected.value.map(row => row.logicalEpisode)))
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
  const request = ++sequence
  loading.value = true
  error.value = ''
  selection.value.clear()
  try {
    const response = await http.previewAni(props.ani, sourceId)
    if (request !== sequence) return
    data.value = normalize(response.data, sourceId)
    if (!labels.value.has(sourceSelect.value)) sourceSelect.value = ''
  } catch {
    if (request === sequence) error.value = '预览加载失败，请重试'
  } finally {
    if (request === sequence) loading.value = false
  }
}

async function delTorrent() {
  if (!cacheHashes.value.length || !props.ani.id) return
  const request = ++sequence
  loading.value = true
  try {
    const res = await http.deleteTorrent(props.ani.id, cacheHashes.value.join(','))
    if (request !== sequence) return
    ElMessage.success(res.message)
    await load()
  } catch {
    if (request === sequence) error.value = '缓存删除失败，请重试'
  } finally {
    if (request === sequence) loading.value = false
  }
}

function notDownload() {
  const numbers = selected.value.map(row => row.episode)
  props.ani.notDownload = [...new Set([...(props.ani.notDownload || []), ...numbers])]
}
function allowDownload() {
  const numbers = new Set(selected.value.map(row => row.episode))
  props.ani.notDownload = (props.ani.notDownload || []).filter(number => !numbers.has(number))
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
  .tools { font-size: 12px; }
  .tools :deep(.el-button) { padding: 6px 8px; }
  .footer .muted { flex: 1; }
}
</style>

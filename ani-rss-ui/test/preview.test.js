import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {test} from 'node:test'
import * as tasks from '../src/js/tasks.js'
import * as config from '../src/js/config.js'
import * as aniHelpers from '../src/js/ani.js'
import {newSubscription, overrides, validSchedule, subscriptionData} from '../src/js/ani.js'
import {logEntry} from '../src/js/logs.js'
import {setImmediate} from 'node:timers/promises'
import {createContext, SourceTextModule, SyntheticModule} from 'node:vm'
import {ref, computed, watch, reactive} from 'vue'
import {compileScript, parse} from 'vue/compiler-sfc'

// Compile the actual setup function. Only the listed imports exist in this context.
async function setup(name, props, http, onMounted) {
  const source = readFileSync(new URL('../src/home/' + name + '.vue', import.meta.url), 'utf8')
  const {descriptor} = parse(source)
  const {content} = compileScript(descriptor, {id: name})
  const context = createContext({window: {}, setInterval() { return 1 }, clearInterval() {}})
  const component = new SourceTextModule(content, {context})
  const imports = new Map([
    ['vue', {ref, computed, watch, onMounted, onUnmounted() {}}],
    ['element-plus', {ElMessage: {success() {}, warning() {}, error() {}}, ElMessageBox: {confirm: async () => {}}}],
    ['@/js/config.js', config],
    ['@/js/ani.js', aniHelpers],
    ...['Mikan', 'Ani', 'Bgm', 'AuthImage'].map(name => ['./' + name + '.vue', {default: {}}]),
    ['@/js/tasks.js', tasks],
    ['@/other/Popconfirm.vue', {default: {}}],
    ['@/js/http.js', http]
  ])
  await component.link(name => {
    const exports = imports.get(name)
    assert.ok(exports, 'Unexpected import ' + name)
    return new SyntheticModule(Object.keys(exports), function () {
      for (const [key, value] of Object.entries(exports)) this.setExport(key, value)
    }, {context})
  })
  await component.evaluate()
  return component.namespace.default.setup(props, {expose() {}, emit() {}})
}

function preview(ani, previewAni, deleteTorrent, downloadRules) {
  return setup('Preview', {ani}, {previewAni, deleteTorrent, downloadRules})
}

test('旧命名号整集禁下和新草稿逻辑集号均可独立解除', async () => {
  const [ani] = JSON.parse(readFileSync(new URL(
    '../../ani-rss-application/src/test/resources/v18/ani.v2.json', import.meta.url)))
  const first = {episode: 1, infoHash: 'a'.repeat(40), master: true}
  const half = {episode: 12.5, infoHash: 'b'.repeat(40), master: true}
  const other = {...first, infoHash: 'c'.repeat(40), master: false}
  let calls = 0
  const view = await preview(ani, async request => {
    calls++
    assert.equal(request, ani)
    return {data: {items: [first, half, other], omitList: [], downloadPath: 'downloads/Orbit/Season 2'}}
  })
  view.show()
  await setImmediate()
  assert.equal(view.loading.value, false)
  assert.deepEqual([...view.showItems.value].map(item => item.episode), [1, 1, 12.5])

  const rows = view.showItems.value
  view.toggle(rows[0], true)
  view.toggle(rows[2], true)
  await view.changeRules('EPISODE', 'BAN')
  assert.deepEqual([...ani.episodeBans], [1, 12.5])
  view.toggleAll(false)
  view.toggle(rows[1], true)
  await view.changeRules('EPISODE', 'ALLOW')
  assert.deepEqual([...ani.notDownload], [])
  assert.deepEqual([...ani.episodeBans], [12.5])
  assert.equal(calls, 1)
})

const orbit = JSON.parse(readFileSync(new URL(
  '../../ani-rss-application/src/test/resources/preview-orbit.json', import.meta.url)))
const [main, mirror, alternate] = orbit.sources

test('联合预览按可见 rowId 批选，跨源同种只删除一次缓存', async () => {
  const draft = reactive({id: 'sample-series', notDownload: [1]})
  const data = structuredClone(orbit)
  for (const row of data.items) row.cached = row.logicalEpisode === 1
  const calls = []
  const view = await preview(draft, async () => ({data}), async (...args) => {
    calls.push(args)
    return {message: 'ok'}
  })
  await view.show()
  assert.deepEqual([...view.showItems.value].map(row => row.rowId), orbit.items.map(row => row.rowId))
  view.toggleAll(true)
  assert.equal(view.hashes.value.length, 3)
  assert.equal(view.episodes.value.size, 2)
  view.status.value = '同种'
  assert.equal(view.selected.value.length, 2)
  await view.delTorrent()
  assert.deepEqual(calls, [['sample-series', main.items[0].infoHash]])
  assert.deepEqual([...draft.notDownload], [1])
  assert.equal(view.selected.value.length, 0)
  view.status.value = '所有状态'
  view.toggleAll(true)
  view.sourceSelect.value = mirror.sourceId
  assert.equal(view.selected.value.length, 1)
  view.sourceSelect.value = ''
  assert.equal(view.selected.value.length, 1)
  await view.changeRules('EPISODE', 'ALLOW')
  assert.deepEqual([...draft.notDownload], [])
  view.sourceSelect.value = alternate.sourceId
  assert.equal(view.selected.value.length, 0)
  view.toggleAll(true)
  await view.changeRules('EPISODE', 'BAN')
  assert.deepEqual([...draft.episodeBans], [1])
  await view.load()
  assert.equal(view.selected.value.length, 0)
})

test('切换订阅、关闭和重开均拒绝过期响应', async () => {
  const draft = reactive({id: 'one', notDownload: []})
  const pending = []
  const view = await preview(draft, () => new Promise(resolve => pending.push(resolve)))
  view.show()
  draft.id = 'two'
  pending[1]({data: orbit})
  await setImmediate()
  view.toggleAll(true)
  pending[0]({data: {items: []}})
  await setImmediate()
  assert.equal(view.selected.value.length, 4)
  view.dialogVisible.value = false
  assert.equal(view.selection.value.size, 0)
  view.show()
  view.dialogVisible.value = false
  view.show()
  pending[2]({data: orbit})
  await setImmediate()
  assert.equal(view.showItems.value.length, 0)
  assert.equal(view.loading.value, true)
  pending[3]({data: orbit})
  await setImmediate()
  assert.equal(view.showItems.value.length, 4)
  assert.equal(view.selected.value.length, 0)
})

test('单源重试保留其余来源和排序', async () => {
  const calls = []
  const view = await preview({id: 'orbit'}, async (_, id) => {
    calls.push(id)
    if (id) return {data: {...orbit, items: main.items, sources: [main]}}
    return {data: {...orbit, items: alternate.items, sources: [
      {...main, status: 'ERROR', error: '请求超时', count: 0, items: []},
      {...mirror, status: 'EMPTY', count: 0, items: []}, alternate]}}
  })
  await view.show()
  assert.equal(view.showItems.value.length, 1)
  view.toggleAll(true)
  await view.load(main.sourceId)
  assert.deepEqual(calls, [undefined, main.sourceId])
  assert.deepEqual([...view.showItems.value].map(row => row.sourceId), [main.sourceId, alternate.sourceId, main.sourceId])
  assert.equal(view.selected.value.length, 0)
  assert.equal(view.data.value.sources[1].status, 'EMPTY')
})

test('有 ID 的新草稿不请求保存，同种联动且允许整集保留单种禁令', async () => {
  const draft = reactive({id: 'new', ruleRevision: 0, notDownload: []})
  let calls = 0
  const view = await preview(draft, async () => ({data: orbit}), null, () => calls++)
  await view.show()
  const rows = view.data.value.items
  view.toggle(rows[0], true)
  await view.changeRules('TORRENT', 'BAN')
  assert.deepEqual([...rows].map(r => r.torrentBanned), [true, true, false, false])
  await view.changeRules('EPISODE', 'BAN')
  assert.deepEqual([...rows].map(r => r.episodeBanned), [true, true, true, false])
  await view.changeRules('EPISODE', 'ALLOW')
  assert.equal(rows.some(r => r.episodeBanned), false)
  assert.equal(rows[1].torrentBanned, true)
  view.toggleAll(false)
  view.toggle(rows[1], true)
  await view.changeRules('TORRENT', 'ALLOW')
  assert.equal(rows.some(r => r.torrentBanned), false)
  assert.equal(calls, 0)
})

test('已保存订阅等待回执，失败不改状态，冲突更新整批并保留表单', async () => {
  const ani = reactive({id: 'saved', formBatch: 'current', ruleRevision: 0, title: '未保存的标题'})
  const requests = []
  const view = await preview(ani, async () => ({data: structuredClone(orbit)}), null,
    request => new Promise((resolve, reject) => requests.push({request, resolve, reject})))
  await view.show()
  const rows = view.data.value.items
  view.toggle(rows[0], true)
  const first = view.changeRules('TORRENT', 'BAN')
  assert.equal(rows[0].torrentBanned, false)
  assert.equal(requests[0].request.formBatch, 'current')
  assert.equal(requests[0].request.changes[0].infoHash, main.items[0].infoHash)
  requests[0].reject(new Error())
  await first
  assert.match(view.error.value, /保存失败/)
  assert.equal(ani.ruleRevision, 0)
  assert.equal(rows[0].torrentBanned, false)
  const second = view.changeRules('TORRENT', 'BAN')
  const snapshot = {...orbit.rules, ruleRevision: 1, submitted: [
    {infoHash: rows[0].infoHash, logicalEpisode: 1, status: 'INTENT'}
  ], torrentBans: [{infoHash: rows[0].infoHash, aliases: []}]}
  requests[1].resolve({data: snapshot})
  await second
  assert.equal(rows[1].torrentBanned, true)
  assert.equal(view.qbState(rows[1].qbStatus), '提交待确认')
  assert.equal(ani.ruleRevision, 1)
  view.toggle(rows[3], true)
  const third = view.changeRules('EPISODE', 'ALLOW')
  assert.equal(requests[2].request.ruleRevision, 1)
  assert.equal(requests[2].request.changes.length, 2)
  requests[2].resolve({data: {...snapshot, conflict: true, ruleRevision: 2, episodeBans: [12.5]}})
  await third
  assert.match(view.error.value, /冲突/)
  assert.equal(ani.title, '未保存的标题')
  assert.equal(ani.ruleRevision, 2)
  assert.equal(rows[3].episodeBanned, true)
  assert.equal(rows[1].torrentBanned, true)
  assert.equal(view.selected.value.length, 0)
})

const empty = async () => ({data: []})
const localReads = {recoveryFiles: empty, listAni: empty, recoveryHistory: empty}

test('上传与消息只加载本地记录，逐文件或逐事件执行指定操作', async () => {
  const calls = []
  const actions = ['retryUpload', 'continueUpload', 'resendMessage']
  const data = actions.map((action, id) => ({action, id: id + 1, hash: 'sample', status: 'UNKNOWN',
    kind: id === 2 ? 'MESSAGE' : 'COPY', external: id === 1 ? 'copy-1' : null}))
  const http = {deliveryTasks: async () => {
    calls.push('load')
    return {data}
  }}
  for (const action of actions) http[action] = async (hash, id) => {
    calls.push([action, hash, id])
    return {message: 'ok'}
  }
  const view = await setup('DeliveryTasks', {mode: 'NORMAL'}, {...localReads, ...http}, fn => fn())
  await setImmediate()
  assert.deepEqual(calls, ['load'])
  for (const row of view.rows.value) {
    await view.resume(row)
    assert.deepEqual(calls.slice(-2), [[row.action, 'sample', row.id], 'load'])
  }
  assert.equal(view.status({kind: 'COPY', status: 'UNKNOWN', external: 'copy-1'}), '查询暂停')
  assert.equal(view.status({status: 'FAILED'}), '明确失败')
  assert.equal(view.status({status: 'CANCELLED'}), '已取消')
  await view.resume({action: null})
  assert.equal(calls.length, 7)
})

test('补发失败后解除忙碌状态，不触发上传或自动重复补发', async () => {
  let calls = 0
  const view = await setup('DeliveryTasks', {mode: 'NORMAL'}, {...localReads,
    deliveryTasks: async () => ({data: []}),
    resendMessage: async () => { calls++; throw new Error('failed') }
  }, fn => fn())
  await setImmediate()
  await view.resume({action: 'resendMessage', hash: 'sample', id: 7, status: 'UNKNOWN', kind: 'MESSAGE'})
  assert.equal(view.busy.value, false)
  assert.equal(calls, 1)
})

test('逐集进度变更起点需预览，确认范围与勾选历史不触发下载', async () => {
  const requests = []
  const screen = await setup('EpisodeProgress', {}, {episodeProgress: async req => {
    requests.push(req)
    return {data: {range: req.range ?? {start: 1, aired: 0, deferred: []}, review: true,
      revision: String(requests.length), rows: [{status: 'REVIEW'}, {status: 'WAIT'}, {status: 'SKIP'}]}}
  }})
  await screen.show({id: 'late'})
  screen.start.value = 7
  screen.delayed.value = '10、11'
  await screen.act('CONFIRM')
  assert.equal(requests.length, 1)
  await screen.preview()
  assert.equal(requests[1].range.start, 7)
  assert.deepEqual([...requests[1].range.deferred], [10, 11])
  screen.check(7, true)
  screen.check(9, true)
  await screen.act('RUN')
  await screen.act('CONFIRM')
  assert.deepEqual(requests.map(r => r.action), ['PREVIEW', 'PREVIEW', 'CONFIRM'])
  assert.deepEqual([...requests[2].history], [7, 9])
  assert.equal(requests[2].revision, '2')
  assert.equal(Object.fromEntries(screen.totals.value)['缺集'], 1)
})

test('仅重试上传携带集号和预览版本，手动暂停拦截投递', async () => {
  const requests = []
  const screen = await setup('EpisodeProgress', {}, {episodeProgress: async req => {
    requests.push(req)
    return {data: {range: {start: 1, aired: 0, deferred: []}, rows: [], revision: 'rev',
      ended: true, excluded: 2, paused: requests.length > 1}}
  }})
  await screen.show({id: 'orbit'})
  assert.equal(screen.outcome.value, '按设置结束，跳过 2 集')
  await screen.act('UPLOAD', 3)
  await screen.act('DOWNLOAD', 4)
  assert.deepEqual(requests.map(r => r.action), ['PREVIEW', 'UPLOAD'])
  assert.equal(requests[1].number, 3)
  assert.equal(requests[1].revision, 'rev')
})

test('特殊集与正片分开，选择 SP 不会把同号正片整集禁下', async () => {
  const ani = {id: 'demo', episodeBans: []}
  const rows = [{episode: 1, logicalEpisode: 1, sourceEpisode: 1, infoHash: 'a'.repeat(40)},
    {episode: 1, logicalEpisode: 1, sourceEpisode: 1, infoHash: 'b'.repeat(40), episodeType: 'SP'}]
  const view = await preview(ani, async () => ({data: {items: rows, omitList: [1]}}))
  await view.show()
  view.toggleAll(true)
  assert.equal(view.episodes.value.size, 2)
  await view.changeRules('EPISODE', 'BAN')
  assert.equal(ani.episodeBans.length, 0)
  assert.match(view.error.value, /按种子/)
  view.status.value = '待补集'
  assert.equal(view.showItems.value.length, 1)
})

test('新订阅不沿用虚构时刻，保留明确默认值', () => {
  const draft = newSubscription({rssScheduleTime: '20:00', upload: false, downloadNew: false})
  assert.equal(draft.rssScheduleTime, '')
  assert.equal(draft.downloadNew, false)
  assert.equal(draft.upload, false)
  assert.equal(draft.message, true)
  assert.equal(draft.autoDeleteLocalFilesHours, 2)
  assert.equal(validSchedule({rssScheduleWeeks: [2], rssScheduleTime: '24:01'}), false)
  assert.ok(validSchedule({rssScheduleWeeks: [1, 7], rssScheduleTime: '00:00'}))
})

test('导出移除页面摘要但保留偏移、覆盖及禁令', () => {
  const row = {customUploadEnable: true, customUploadPathTarget: '/test', offsetScope: 'EPISODE',
    offset: -27, episodeBans: [1], ruleRevision: 3, customTagsEnable: true, customTags: ['a']}
  assert.deepEqual(subscriptionData({...row, progressIssues: [], progressLabel: 'test'}), row)
  assert.equal(overrides(row), '上传目录、标签')
})

test('只允许服务器授权且符合终态与 ID 条件的任务操作', () => {
  const task = {kind: 'COPY', status: 'UNKNOWN', hash: 'same', id: 1, action: 'continueUpload'}
  assert.equal(tasks.permitted(task), false)
  assert.equal(tasks.permitted({...task, external: 'id', action: 'retryUpload'}), false)
  assert.equal(tasks.permitted({...task, external: 'id', status: 'FAILED'}), false)
  assert.equal(tasks.permitted({...task, action: 'resendMessage'}), false)
  assert.equal(tasks.status({...task, external: 'id', error: '查询异常'}), '查询失败')
  assert.equal(tasks.status({...task, action: null}), '提交未知')
})

test('同 hash 按复制 ID 关联，人工确认拒绝未决 ID 和目标不一致', () => {
  const base = {kind: 'COPY', status: 'UNKNOWN', hash: 'same', subscription: 'ani', sourceId: 'b'}
  const rows = tasks.taskRows([{...base, id: 3, target: '/a'}, {...base, id: 4, target: '/b'}],
    [{copy: 4, identity: 'b', destination: '/b', upload: 'UNKNOWN', cleanup: 9, status: 'UNKNOWN', reason: '人工保留'}],
    [], [{id: 'ani', standbyRssList: [{sourceId: 'b', label: 'Mirror'}]}])
  assert.equal(rows[0].file, undefined)
  assert.equal(rows[1].source, '备源 Mirror')
  assert.equal(tasks.canConfirm(rows[1]), true)
  assert.equal(tasks.canConfirm({...rows[1], external: 'id'}), false)
  assert.equal(tasks.canConfirm({...rows[1], target: '/changed'}), false)
  assert.equal(tasks.status(rows[2]), '人工保留')
})

test('恢复模式禁止重试，人工保留及逐文件确认只传文件身份与目标', async () => {
  const requests = []
  const api = {...localReads, deliveryTasks: empty, recoveryDecision: async req => {
    requests.push({...req})
    return {message: 'ok'}
  }}
  const props = reactive({mode: 'LOCAL'})
  const view = await setup('DeliveryTasks', props, api, fn => fn())
  await setImmediate()
  const file = {identity: 'x', copy: 2, destination: '/a', upload: 'UNKNOWN'}
  const task = {kind: 'COPY', status: 'UNKNOWN', file, target: '/a'}
  await view.decide(task, 'HOLD')
  assert.equal(requests.length, 0)
  props.mode = 'MANUAL'
  await Promise.all([view.decide(task, 'CONFIRM_UPLOADED'), view.decide(task, 'CONFIRM_UPLOADED')])
  assert.deepEqual(requests, [{copy: 2, identity: 'x', destination: '/a', action: 'CONFIRM_UPLOADED'}])
  assert.match(tasks.cleanupText({earliest: 500}, {upload: true, autoDeleteLocalFilesEnable: true}, 'LOCAL'), /暂停/)
})

test('日志只展示脱敏文本，区分三种 RSS 结果', () => {
  for (const message of ['?sign=fixture', 'Bearer fixture', 'response: fixture', '{"key":"fixture"}']) {
    assert.doesNotMatch(logEntry({message}).text, /fixture/)
  }
  assert.deepEqual(['EMPTY', 'HTTP 502', '无新集'].map(value => logEntry({message: 'RSS 结果=' + value}).outcome),
    ['合法空源', '来源失败', '无新增'])
})

test('上传与两种消息认证分别校验缺失字段', () => {
  const row = {serverChanSendKey: 'demo', serverChanType: 'SERVER_CHAN', statusList: ['OMIT']}
  assert.equal(config.missingFields(row, false), '')
  assert.match(config.missingFields({...row, serverChanType: 'SERVER_CHAN_3'}, false), /API URL/)
  assert.match(config.missingFields(row, true), /上传目录/)
})

test('添加订阅保留手填名称和两条链接，读取期间只请求一次', async () => {
  const calls = []
  const view = await setup('Add', {}, {rssToAni: async data => {
    calls.push(data)
    return {data: {...data, title: '手填', image: 'https://image.tmdb.org/t/p/w342/s.jpg', cover: 'local.jpg'}}
  }})
  view.show()
  const input = view.input.value
  Object.assign(input, {type:'other', title:' 手填 ', url:' https://fixture.invalid/rss ', tmdbUrl:' https://tmdb.org/tv/1 '})
  view.selectSubject({id: 19, nameCn:'另一名称'})
  await Promise.all([view.getRss(), view.getRss()])
  assert.deepEqual({...calls[0]}, {type:'other', url:'https://fixture.invalid/rss', title:'手填',
    bgmUrl:'https://bgm.tv/subject/19', tmdbUrl:'https://tmdb.org/tv/1'})
  assert.equal(calls.length, 1)
  assert.equal(view.coverLabel(view.ani.value),'TMDB 封面')
  assert.equal(view.ani.value.title,'手填')
  assert.equal(view.busy.value,false)
})

test('其他 RSS 可以只给 TMDB，失败保留输入，重开清空草稿', async () => {
  let attempts = 0
  const view = await setup('Add', {}, {rssToAni: async data => {
    if (!attempts++) throw Error('timeout')
    return {data: {...data, title:'Orbit', cover:'cover.png'}, message:'未取得封面'}
  }})
  view.show()
  Object.assign(view.input.value, {type:'other',url:'https://fixture.invalid'})
  await view.getRss()
  assert.equal(attempts,0)
  view.input.value.tmdbUrl = 'https://tmdb.org/movie/411'
  await view.getRss()
  assert.equal(view.busy.value,false)
  assert.equal(view.ani.value,null)
  assert.equal(view.input.value.tmdbUrl,'https://tmdb.org/movie/411')
  await view.getRss()
  assert.equal(view.coverLabel(view.ani.value),'暂无封面')
  assert.equal(view.notice.value,'未取得封面')
  view.show()
  assert.equal(view.input.value.tmdbUrl,'')
  assert.equal(view.ani.value,null)
})

test('蜜柑选组后可补两条链接，保留字幕组规则', async () => {
  let calls = 0
  const view = await setup('Add', {}, {rssToAni: async data => {
    calls++
    return {data: {...data, title:'Orbit', image:'https://lain.bgm.tv/image.png', cover:'local.png'}}
  }})
  view.show()
  view.mikanCallback({url:'https://fixture.invalid/rss', group:'Orbit', match:'["1080"]'})
  assert.equal(calls,0)
  Object.assign(view.input.value, {bgmUrl:'https://bgm.tv/subject/19',tmdbUrl:'https://tmdb.org/tv/1'})
  await view.getRss()
  assert.equal(view.coverLabel(view.ani.value),'Bangumi 封面')
  assert.equal(view.ani.value.tmdbUrl,'https://tmdb.org/tv/1')
  assert.deepEqual([...view.ani.value.match],['{{Orbit}}:1080'])
})

const deletionPlan = {ids:['one'], confirmation:'ok', conflicts:[], protectedFiles:[]}
function deletion(http) {
  return setup('Del', {}, {
    pendingDeletion: async () => ({data:{ids:[], retired:[]}}),
    previewDeletion: async () => ({data:deletionPlan}),
    ...http
  }, () => {})
}

test('取消永久删除只预览，清除确认凭据', async () => {
  let called = 0
  const view = await deletion({deleteAni: () => called++})
  await view.show([{id:'one', title:'A'}])
  assert.ok(view.canConfirm.value)
  view.cancel()
  await view.confirm()
  assert.equal(called, 0)
  assert.equal(view.plan.value, null)
})
test('共享任务冲突禁止提交', async () => {
  const view = await deletion({previewDeletion:async () => ({data:{...deletionPlan,conflicts:['共享']}})})
  await view.show([{id:'one', title:'A'}])
  assert.equal(view.canConfirm.value, false)
})
test('批删绑定清单，连续点击只提交一次，失败不展示完成', async () => {
  const calls = []
  const view = await deletion({
    previewDeletion:async ids => ({data:{...deletionPlan,ids}}),
    deleteAni: async (ids,token,resume) => {
      calls.push([[...ids],token,resume])
      return {data:[{status:'RETRY'}]}
    }
  })
  await view.show([{id:'one',title:'A'}, {id:'two',title:'B'}])
  await Promise.all([view.confirm(),view.confirm()])
  assert.deepEqual(calls,[[['one','two'],'ok',false]])
  assert.equal(view.results.value[0].status,'RETRY')
  assert.ok(view.visible.value)
})
test('续办严格使用服务端未完成清单', async () => {
  let sent
  const view = await deletion({
    pendingDeletion:async () => ({data:{ids:['old'],phase:'FILES',confirmation:'previous'}}),
    deleteAni:async (ids,token,resume) => {
      sent = [[...ids],token,resume]
      return {data:[{status:'BLOCKED'}]}
    }
  })
  await view.show([{id:'new',title:'A'}])
  await view.confirm()
  assert.deepEqual(sent,[['old'],'previous',true])
})

test('show unresolved qB pauses separately from upload success', () => {
  const file = {pause: JSON.stringify({phase: 'REVIEW'}), status: 'READY', earliest: 500}
  assert.equal(tasks.status({kind: 'CLEANUP', file, status: 'READY'}), '做种待核对')
  assert.match(tasks.cleanupText(file, {}, 'NORMAL'), /自动清理已暂停/)
  assert.equal(tasks.status({kind: 'COPY', file, status: 'SUCCEEDED'}), '上传成功')
  file.pause = JSON.stringify({phase: 'RELEASED'})
  assert.equal(tasks.status({kind: 'CLEANUP', file, status: 'READY'}), '等待清理')
})

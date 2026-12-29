import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {test} from 'node:test'
import {setImmediate} from 'node:timers/promises'
import {createContext, SourceTextModule, SyntheticModule} from 'node:vm'
import {ref, computed, watch, reactive} from 'vue'
import {compileScript, parse} from 'vue/compiler-sfc'

// Compile the actual setup function. Only the listed imports exist in this context.
async function preview(ani, previewAni, deleteTorrent) {
  const source = readFileSync(new URL('../src/home/Preview.vue', import.meta.url), 'utf8')
  const {descriptor} = parse(source)
  const {content} = compileScript(descriptor, {id: 'preview'})
  const context = createContext({})
  const component = new SourceTextModule(content, {context})
  const imports = new Map([
    ['vue', {ref, computed, watch}],
    ['element-plus', {ElMessage: {success() {}}}],
    ['@/other/Popconfirm.vue', {default: {}}],
    ['@/js/http.js', {previewAni, deleteTorrent}]
  ])
  await component.link(name => {
    const exports = imports.get(name)
    assert.ok(exports, 'Unexpected import ' + name)
    return new SyntheticModule(Object.keys(exports), function () {
      for (const [key, value] of Object.entries(exports)) this.setExport(key, value)
    }, {context})
  })
  await component.evaluate()
  return component.namespace.default.setup({ani}, {expose() {}})
}

test('v1.8 预览按集禁下，选择同集另一种也能解除禁下', async () => {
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
  view.notDownload()
  assert.deepEqual([...ani.notDownload], [1, 12.5])
  view.toggleAll(false)
  view.toggle(rows[1], true)
  view.allowDownload()
  assert.deepEqual([...ani.notDownload], [12.5])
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
  view.allowDownload()
  assert.deepEqual([...draft.notDownload], [])
  view.sourceSelect.value = alternate.sourceId
  assert.equal(view.selected.value.length, 0)
  view.toggleAll(true)
  view.notDownload()
  assert.deepEqual([...draft.notDownload], [1])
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

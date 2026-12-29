import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {test} from 'node:test'
import {setImmediate} from 'node:timers/promises'
import {createContext, SourceTextModule, SyntheticModule} from 'node:vm'
import {ref} from 'vue'
import {compileScript, parse} from 'vue/compiler-sfc'

// Compile the actual setup function. Only the listed imports exist in this context.
async function preview(ani, previewAni, deleteTorrent) {
  const source = readFileSync(new URL('../src/home/Preview.vue', import.meta.url), 'utf8')
  const {descriptor} = parse(source)
  const {content} = compileScript(descriptor, {id: 'preview'})
  const context = createContext({})
  const component = new SourceTextModule(content, {context})
  const imports = new Map([
    ['vue', {ref}],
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
  assert.deepEqual([...view.showItems.value].map(item => item.episode), [1, 12.5, 1])

  view.handleSelectionChange([first, half])
  view.notDownload()
  assert.deepEqual([...ani.notDownload], [1, 12.5])
  view.handleSelectionChange([other])
  view.allowDownload()
  assert.deepEqual([...ani.notDownload], [12.5])
  assert.equal(calls, 1)
})

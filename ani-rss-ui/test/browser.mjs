// Run against a built dist. Playwright intercepts every request, including static assets.
import assert from 'node:assert/strict'
import {readFileSync, mkdirSync} from 'node:fs'
import {execFileSync} from 'node:child_process'
import {aniData} from '../src/js/ani.js'
import {configData} from '../src/js/config.js'

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core')
const out = process.env.SHOTS || 'screenshots'
mkdirSync(out, {recursive: true})
const orbit = JSON.parse(readFileSync('../ani-rss-application/src/test/resources/preview-orbit.json'))
const [primary, mirror] = orbit.sources
const hash = primary.items[0].infoHash
const templates = Array.from({length: 17}, (_, i) => ({
  name: 'Orbit ' + (i + 1), enable: true, useRegex: true, mustContain: '1080[Pp]', mustNotContain: '合集' + i
}))
const series = {...aniData, id: 'orbit', formBatch: 'test', title: '环轨信号 · Orbit', offset: -27, offsetScope: 'RENAME',
  sourceId: primary.sourceId, url: 'https://fixture.invalid/main', season: 2, cover: 'cover',
  standbyRssList: [{sourceId: mirror.sourceId, label: 'Mirror', offset: 0, url: 'https://fixture.invalid/backup'}],
  rssDownloadRuleName: 'Orbit 17', customTagsEnable: true, customTags: ['Orbit'], totalEpisodeNumber: 12,
  customUploadEnable: true, customUploadPathTarget: '/cloud/Orbit', customDownloadPath: true,
  downloadPath: '/downloads/Orbit', customRenameTemplateEnable: true, totalEpisodeNumberLocked: true,
  progressSummary: '下载完成 9 · 上传成功 8 · 待传 1 · 缺集 1 · 已跳过 1 · 待确认 1', progressLabel: '缺 1 集',
  progressIssues: [{status: 'SKIP', number: 6, source: '主源', reason: '整集禁下'}], episodeBans: [6]}
const base = {subscription: 'orbit', hash, season: 2, type: 'TV', sourceId: mirror.sourceId, episode: '3',
  attempts: 1, kind: 'COPY', status: 'UNKNOWN'}
const tasks = [
  {...base, id: 11, error: '查询异常', action: 'continueUpload', external: 'copy-11', target: '/cloud/Orbit/03.mkv'},
  {...base, id: 10, error: '提交结果未知', target: '/cloud/Orbit/03.ass'},
  {...base, id: 9, error: '推送失败', kind: 'MESSAGE', target: 'DOWNLOAD_END', action: 'resendMessage'},
  {...base, id: 8, error: '提交限流', action: 'retryUpload', target: '/cloud/Orbit/03.srt'},
  {...base, id: 7, status: 'SUCCEEDED', episode: '2', target: '/cloud/Orbit/02.mkv'},
  {...base, id: 6, status: 'FAILED', error: '复制失败，需核对是否部分写入', external: 'failed', episode: '4'},
  {...base, id: 5, status: 'ACCEPTED', kind: 'DOWNLOAD', episode: '5', sourceId: primary.sourceId}
]
const files = tasks.filter(t => t.kind === 'COPY').map(t => ({
  copy: t.id, subscription: 'orbit', season: 2, hash, source: '/downloads/Orbit/' + t.id + '.mkv', size: 2048,
  identity: 'local-' + t.id, destination: t.target, upload: t.status, ...(t.id === 7 ?
    {cleanup: 12, earliest: Date.now() + 7200000, status: 'UNKNOWN', reason: '人工保留'} : {})
}))

async function check(browser, width) {
  const page = await browser.newPage({viewport: {width, height: width > 500 ? 940 : 812}, locale: 'zh-CN'})
  page.setDefaultTimeout(5000)
  const errors = [], requests = []
  let mode = 'NORMAL', empty = false, fail = true, archive, imported = false, first = true
  let video, added
  let ani = structuredClone(series)
  let config = {...configData, rssDownloadRuleTemplates: templates, proxy: true, proxyHost: 'localhost',
    downloadToolHost: 'http://localhost:8080', version: 'demo', uploadSettings: [{enable: false, openListUploadPath: '/cloud'}],
    messageSettings: [{enable: false, serverChanType: 'SERVER_CHAN', statusList: ['OMIT']}]}
  if (process.env.BUILD_INFO) {
    config.buildInfo = readFileSync(process.env.BUILD_INFO, 'utf8').trim()
    config.version = config.buildInfo.split('\n')[0].split('=')[1]
  }
  page.on('pageerror', e => errors.push(e.message))
  page.on('console', msg => { if (['error','warning'].includes(msg.type())) errors.push(msg.text()) })

  await page.route('**/*', async route => {
    const request = route.request(), url = new URL(request.url()), path = url.pathname
    const reject = () => { errors.push('Unexpected URL ' + path); return route.abort() }
    if (url.host !== 'test.invalid' || /fixture-session|[?&](s|sign|token|key)=/i.test(url.href)) return reject()
    if (path.startsWith('/files/') && process.env.FONT_DIR) {
      return route.fulfill({path: process.env.FONT_DIR + path})
    }
    if (path === '/') {
      const css = process.env.FONT_DIR ? readFileSync(process.env.FONT_DIR + '/400.css','utf8')
          .replaceAll("'Noto Sans SC'", "'PingFang SC'") : ''
      return route.fulfill({contentType: 'text/html', body: readFileSync('dist/index.html','utf8')
          .replace('</head>', '<style>' + css + '</style></head>')})
    }
    if (/^\/(assets\/[\w.-]+|favicon.ico|icon.svg|manifest.json)$/.test(path)) return route.fulfill({path: 'dist' + path})
    if (!path.startsWith('/api/')) return reject()
    const key = path.slice(5)
    requests.push(key)
    const json = (data, code = 200) => route.fulfill({json: {code, message: code === 200 ? '成功' : '保存失败', t: Date.now(), data}})
    switch (key) {
      case 'pendingDeletion': return json({ids:[],retired:[]})
      case 'previewDeletion': return json({ids:request.postDataJSON(),tasks:2,files:6,bytes:1073741824,
        risk:3,conflicts:[],protectedFiles:['/downloads/Orbit/control.mkv'],confirmation:'example'})
      case 'recoveryMode': return json(mode)
      case 'login': return json('fixture-session')
      case 'testIpWhitelist': return json(null, 400)
      case 'playList': return json([{title:'Orbit 03', filename:'media', name:'Orbit.webm', extName:'webm',
        lastModify:Date.now(), size:'21M', subtitles:[]}])
      case 'getSubtitles': return json([])
      case 'file':
        if (url.searchParams.get('filename') === 'media') return route.fulfill({contentType:'video/webm', body:video})
        return route.fulfill({path: 'dist/icon-128.png'})
      case 'config': return json(url.search ? {weekShow:true, showPlaylist:true, scoreShow:true} : config)
      case 'testNotification':
        if (!['OPEN_LIST_UPLOAD','SERVER_CHAN'].includes(request.postDataJSON().notificationType)) errors.push('channel')
        return json(null)
      case 'rssToAni': {
        const body = request.postDataJSON()
        assert.equal(body.bgmUrl, 'https://bgm.tv/subject/99111')
        assert.equal(body.tmdbUrl, 'https://www.themoviedb.org/tv/411')
        return json({...aniData, ...body, id:'draft', cover:'orbit.png', image:'https://image.tmdb.org/t/p/w342/fixture.jpg',
          title:'环轨', tmdb:{id:'411', name:'Orbit'}, themoviedbName:'Orbit'})
      }
      case 'addAni':
        added = request.postDataJSON()
        return json(null)
      case 'listAni': return json(empty ? [] : [ani, {...series, id: 'long', title: '很长的番剧标题'.repeat(12)},
        {...series, id: 'ova', title: '星海纪行 · 特别篇', ova: true, score: 8.4}])
      case 'deliveryTasks': return json(empty ? [] : tasks)
      case 'recoveryFiles': return json(empty ? [] : files)
      case 'recoveryHistory': return json(empty ? [] : [{hash: 'old', status: 'UNCONFIRMED'}])
      case 'logs': return json(url.search ? [{message: '#11 COPY INTENT', level: 'INFO'}] :
        ['EMPTY', 'HTTP 502', '无新集', '?sign=fixture-secret'].map(value => ({message: 'Orbit RSS 来源=主源 结果=' + value, level: 'INFO'})))
      case 'previewAni': {
        const data = structuredClone(orbit)
        if (first) {
          data.sources[0] = {...primary, items: [], status: 'ERROR', error: 'HTTP 502', count: 0}
          data.items = data.items.filter(i => !i.master)
        }
        data.rules = {...data.rules, ruleRevision: ani.ruleRevision, torrentBans: ani.torrentBans}
        first = false
        return json(data)
      }
      case 'downloadRules': {
        const changes = request.postDataJSON().changes
        ani.torrentBans = [{infoHash: changes[0].infoHash, aliases: []}]
        return json({...orbit.rules, ruleRevision: ++ani.ruleRevision, submitted: [], torrentBans: ani.torrentBans})
      }
      case 'downloadPath': return json({downloadPath: ani.downloadPath, change: false})
      case 'setAni':
        if (fail) { fail = false; return json(null, 400) }
        ani = request.postDataJSON()
        return json(null)
      case 'setConfig': config = request.postDataJSON(); return json(null)
      case 'exportConfig':
        archive = execFileSync('python3', ['-c', 'import sys,zipfile; z=zipfile.ZipFile(sys.stdout.buffer,"w");z.writestr("sample.json",sys.stdin.buffer.read());z.close()'],
          {input: JSON.stringify({ani, config})})
        return route.fulfill({contentType: 'application/zip', body: archive})
      case 'importConfig':
        imported = request.postDataBuffer().includes(archive)
        ;({ani, config} = JSON.parse(execFileSync('python3', ['-c',
          'import io,sys,zipfile;sys.stdout.buffer.write(zipfile.ZipFile(io.BytesIO(sys.stdin.buffer.read())).read("sample.json"))'], {input: archive})))
        return json(null)
      case 'recoveryDecision':
        if (request.postDataJSON().copy !== 10) errors.push('wrong copy')
        return json({})
      case 'retryUpload': case 'continueUpload': case 'resendMessage': return json({})
      case 'episodeProgress': return json({range:{start:1,aired:0,deferred:[]},rows:ani.progressIssues, warnings:[]})
      default: return reject()
    }
  })
  const button = (name, el = page) => el.getByRole('button', {name, exact: true}).first()
  const tab = name => page.getByRole('tab', {name, exact: true}).click()
  const close = async () => { await page.keyboard.press('Escape'); await page.waitForTimeout(360) }
  const shot = async name => {
    await page.waitForTimeout(420)
    if (name !== 'failed') await page.locator('.el-message').first().waitFor({state:'hidden'})
    await page.evaluate(() => document.fonts.ready)
    await page.screenshot({path: out + '/' + name + '-' + width + '.png'})
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
  }
  try {
    await page.goto('https://test.invalid/')
    await page.getByPlaceholder('用户名').fill('demo')
    await page.getByPlaceholder('密码').fill('example')
    await button('登录').click()
    await button('编辑').waitFor()
    await shot('subscriptions')
    await button('删除').click()
    await page.getByText(/2 个 qB 任务/).waitFor()
    assert.ok(await button('确认永久删除').isEnabled())
    await shot('deletion')
    await button('取消').click()
    await page.waitForTimeout(380)
    assert.ok(!requests.includes('deleteAni'))
    // A short, silent browser-generated fixture exercises the native player without a network server.
    video = Buffer.from(await page.evaluate(async () => {
      const canvas = document.createElement('canvas')
      const context = canvas.getContext('2d')
      const recorder = new MediaRecorder(canvas.captureStream(8), {mimeType:'video/webm'})
      const data = new Promise(resolve => recorder.ondataavailable = async e =>
        resolve(Array.from(new Uint8Array(await e.data.arrayBuffer()))))
      recorder.start()
      context.fillRect(0,0,80,80)
      await new Promise(resolve => setTimeout(resolve, 350))
      recorder.stop()
      return data
    }))
    await button('播放').click()
    await button('在线播放').click()
    await page.waitForFunction(() => document.querySelector('video')?.readyState >= 2)
    await close()
    await close()
    await button('缺 1 集').click()
    await page.getByText('预览范围').waitFor()
    await close()
    await button('预览').click()
    await page.getByText('HTTP 502').waitFor()
    await page.locator('.preview tbody .el-checkbox__inner').first().click()
    await button('禁止种子').click()
    await page.getByText('禁令已保存', {exact:true}).waitFor()
    await shot('preview')
    await button('刷新').click()
    await page.locator('.preview tbody').getByText('同种', {exact:true}).first().waitFor()
    await close()
    await button('编辑').click()
    const editor = page.locator('.subscription-form')
    await editor.locator('summary').click()
    await editor.locator('summary').click()
    await button('确定').click()
    await page.getByText('保存失败', {exact:true}).waitFor()
    assert.equal(await editor.locator('input').first().inputValue(), series.title)
    await button('确定').click()
    await editor.waitFor({state:'detached'})
    for (const key of ['offsetScope','offset','downloadPath','customUploadPathTarget','customRenameTemplate','customTags','standbyRssList','rssDownloadRuleName']) {
      assert.deepEqual(ani[key], series[key])
    }
    assert.equal(ani.torrentBans.length, 1)
    await button('任务').click()
    const row = id => page.locator('.task').filter({hasText: '#' + id})
    await row(11).locator('summary').click()
    assert.ok((await row(11).locator('.task-title').boundingBox()).width > 155)
    await shot('tasks')
    await page.getByPlaceholder('集号').fill('5')
    assert.equal(await page.locator('.task').count(), 1)
    await page.getByPlaceholder('集号').clear()
    await row(11).locator('summary').click()
    await button('任务日志', row(11)).click()
    await page.getByText('#11 COPY INTENT').waitFor()
    await close()
    for (const [id,label] of [[11,'继续查询'],[9,'重发消息'],[8,'重试上传'],[10,'确认该文件已上传']]) {
      if (id !== 11) await row(id).locator('summary').click()
      await button(label, row(id)).click()
      if (id === 10) {
        await page.getByText(/预计最早/).waitFor()
        await button('已核对，确认上传').click()
      }
      await page.waitForTimeout(180)
    }
    assert.deepEqual(requests.filter(k => ['continueUpload','resendMessage','retryUpload','recoveryDecision'].includes(k)),
        ['continueUpload','resendMessage','retryUpload','recoveryDecision'])
    await close()
    await button('日志').click()
    await page.getByText('RSS 合法空源').waitFor()
    assert.ok(!(await page.locator('body').innerText()).includes('fixture-secret'))
    await shot('logs')
    await close()
    await button('设置').click()
    if (process.env.BUILD_INFO) {
      await tab('版本')
      await page.getByText('ANI-RSS ' + config.version, {exact:true}).waitFor()
      assert.equal(await page.locator('p.build').innerText(), config.buildInfo)
      await shot('release')
    }
    await tab('RSS 模板')
    await page.locator('.rule-template-card').first().waitFor()
    assert.equal(await page.locator('.rule-template-card').count(),17)
    await tab('上传')
    await shot('settings')
    await button('检查地址与密钥格式').click()
    await tab('消息')
    await page.getByText('消息事件').waitFor()
    await button('发送测试消息').click()
    await tab('常规')
    await page.locator('.settings summary').click()
    await page.locator('.settings summary').click()
    await button('保存设置').click()
    await button('保存设置').waitFor({state:'hidden'})
    await page.reload()
    await button('设置').click()
    await tab('备份')
    const pending = page.waitForEvent('download')
    await button('导出设置').click()
    const download = await pending
    await page.locator('.settings input[type=file]').setInputFiles({name:'sample.zip', mimeType:'application/zip',
      buffer:readFileSync(await download.path())})
    await Promise.all([page.waitForEvent('load'), button('确认导入').click()])
    await button('编辑').waitFor()
    assert.ok(imported)
    assert.deepEqual(config.rssDownloadRuleTemplates, templates)
    assert.equal(config.proxyHost, 'localhost')
    assert.equal(config.uploadSettings[0].openListUploadPath, '/cloud')
    assert.deepEqual(config.messageSettings[0].statusList, ['OMIT'])
    assert.equal(requests.filter(k => k === 'testNotification').length, 2)
    assert.equal(ani.offset, -27)
    assert.equal(ani.customUploadPathTarget, '/cloud/Orbit')
    await button('添加').click()
    await page.getByText('添加订阅', {exact:true}).click()
    await page.getByText('其他 RSS', {exact:true}).click()
    await page.getByPlaceholder('粘贴单部作品的 RSS 链接').fill('https://fixture.invalid/rss')
    await page.getByPlaceholder('https://bgm.tv/subject/123').fill('https://bgm.tv/subject/99111')
    await page.getByPlaceholder('剧集、季或电影链接（可选）').fill('https://www.themoviedb.org/tv/411')
    await shot('metadata')
    await button('读取资料').click()
    await page.getByText('TMDB 封面').waitFor()
    await page.locator('.summary img[src^="blob:"]').waitFor()
    await shot('metadata-result')
    await button('修改链接').click()
    assert.equal(await page.getByPlaceholder('https://bgm.tv/subject/123').inputValue(), 'https://bgm.tv/subject/99111')
    await button('读取资料').click()
    await page.getByText('TMDB 封面').waitFor()
    await button('确定', page.getByRole('dialog', {name:'添加订阅'})).click()
    await button('读取资料').waitFor({state:'hidden'})
    await page.getByText('TMDB 封面').waitFor({state:'hidden'})
    assert.equal(added.tmdb.id,'411')
    assert.equal(added.title,'环轨')
    assert.equal(added.bgmUrl,'https://bgm.tv/subject/99111')
    assert.equal(added.cover,'orbit.png')
    assert.equal(requests.filter(k => k === 'addAni').length,1)
    mode = 'LOCAL'
    const start = requests.length
    await page.reload()
    await button('任务').click()
    await page.getByPlaceholder('集号').fill('2')
    await row(7).locator('summary').click()
    await shot('recovery')
    assert.ok(requests.slice(start).every(k => ['config','listAni','deliveryTasks','recoveryMode','recoveryFiles','recoveryHistory'].includes(k)))
    await close()
    empty = true
    await page.reload()
    await page.getByText('暂无符合条件的订阅').waitFor()
    await button('任务').click()
    await page.getByText('暂无匹配的任务').waitFor()
    assert.deepEqual(errors, [])
    console.log('PASS', width, requests.length, [...new Set(requests)].join(' '))
  } catch (e) {
    console.error(errors, requests.slice(-10), (await page.locator('body').innerText()).slice(-600))
    await shot('failed')
    throw e
  } finally {
    await page.close()
  }
}

const browser = await chromium.launch({executablePath: process.env.CHROME, args:['--disable-gpu']})
try {
  for (const width of [1440,375]) await check(browser, width)
} finally {
  await browser.close()
}

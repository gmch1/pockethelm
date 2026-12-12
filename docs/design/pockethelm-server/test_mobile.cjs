// Offline UI checks. Run with playwright-core and CHROME pointing to a Chromium executable.
const assert = require('node:assert/strict')
const { pathToFileURL } = require('node:url')
const { chromium } = require('playwright-core')
const url = pathToFileURL(__dirname + '/mobile.html').href

async function test(browser, width, height) {
  const p = await browser.newPage({ viewport: { width, height } })
  const errors = []
  p.on('request', (r) => {
    if (/^https?:/.test(r.url())) errors.push('unexpected network request')
  })
  p.on('pageerror', (e) => errors.push(e.message))
  p.setDefaultTimeout(2400)
  await p.goto(url)
  const el = (action) => p.locator('[data-do="' + action + '"]:visible').first()
  const tap = (action) => el(action).click()
  const draft = p.locator('#draft')
  const text = (target) => p.locator(target).innerText()
  const contains = async (target, s) =>
    assert.ok((await text(target)).includes(s), target + ' should show ' + s)
  const fit = async (stage) =>
    assert.deepEqual(
      await p.evaluate(() =>
        [
          ...document.querySelectorAll(
            'body,#list,#items,.tabbar,#chat,#flow,#dock,#buttons,.pending,.scroll,.card .row',
          ),
        ]
          .filter((e) => e.clientWidth && e.scrollWidth > e.clientWidth + 1)
          .map((e) => [e.id || e.className, e.scrollWidth - e.clientWidth]),
      ),
      [],
      width + ' ' + stage,
    )
  const list = async () => {
    if (width <= 800) await tap('back')
  }
  await fit('list')
  await tap('find')
  await p.locator('#search').fill('pocket-img')
  assert.equal(await p.locator('.entry').count(), 2)
  await p.locator('#find button').click()
  await tap('open:0')
  await fit('chat')
  await tap('photo:scene')
  await tap('zoom')
  await tap('close')
  await tap('process')
  await contains('#history', 'ImageLoader.kt')
  await tap('diff')
  await tap('quote')
  assert.match(await draft.inputValue(), /ImageLoader/)
  assert.ok(!(await el('promote:1').isVisible()))
  await draft.fill('另一份草稿')
  await fit('write')
  await contains('#tray', '补上低内存设备的测试')
  await el('queued:2').click({ delay: 670 })
  await contains('dialog', '消息操作')
  await contains('dialog', '插入当前任务')
  assert.equal(await p.locator('dialog [data-do="edit:1"]').count(), 0)
  await fit('sheet')
  await tap('edit:2')
  await p.locator('#edit').fill('检查低内存机型')
  await tap('save:2')
  await tap('up:2')
  await tap('promote:2')
  await contains('#history', '检查低内存机型')
  await contains('#tray', '待发送 1')
  assert.equal(await draft.inputValue(), '另一份草稿')
  assert.equal(await p.locator('#buttons [data-do="direct"], #buttons [data-do="stop"]').count(), 0)
  await tap('enqueue')
  await contains('#tray', '另一份草稿')
  await draft.fill('先看列表')
  await el('enqueue').click({ delay: 670 })
  await contains('dialog', '立即发送')
  assert.equal(await draft.inputValue(), '先看列表')
  await p.locator('dialog [data-do="direct"]').click()
  await contains('#history', '先看列表')
  await draft.fill('保留输入')
  await tap('model')
  await tap('pref')
  assert.ok(await el('direct').isVisible())
  assert.ok(!(await el('enqueue').isVisible()))
  await el('direct').press('ArrowDown')
  await contains('dialog', '排队发送')
  await tap('close')
  await tap('model')
  await tap('pref')
  await draft.fill('')
  await contains('#tray', '待发送 2')
  await tap('more')
  await tap('finish')
  await contains('#history', '缩略图测试通过')
  await contains('#history', '再检查一下大图预览')
  await p.locator('#history .photo').last().click()
  await tap('zoom')
  await tap('close')
  await tap('stop')
  await tap('halt')
  await contains('#tray', '已暂停')
  await tap('resume')
  await contains('#history', '另一份草稿')
  await tap('more')
  await p.locator('dialog [data-do="machine"]').click()
  await tap('offline')
  await draft.fill('断线草稿')
  assert.ok(await el('enqueue').isDisabled())
  await tap('reconnect')
  await contains('#history', '离线期间完成')
  assert.equal(await draft.inputValue(), '断线草稿')
  await list()
  await tap('open:2')
  await draft.fill('dsh 任务')
  assert.ok(!(await el('direct').isVisible()))
  await tap('enqueue')
  await tap('queue')
  await fit('acp')
  assert.equal(await p.locator('dialog [data-do^="promote:"]').count(), 0)
  await tap('remove:3')
  await tap('removeOk:3')
  await tap('close')
  await list()
  await tap('tab:待处理')
  await tap('open:1')
  await tap('allow')
  await contains('#history', '正在处理')
  await list()
  await tap('new')
  await tap('create')
  await tap('add')
  await tap('example')
  await tap('start')
  assert.ok(await p.locator('#history .photo').isVisible())
  await tap('more')
  await p.locator('dialog [data-do="machine"]').click()
  await tap('theme')
  assert.equal(await p.locator('html').getAttribute('data-theme'), 'dark')
  await fit('dark')
  assert.deepEqual(errors, [])
  await p.close()
  console.log(width + 'x' + height + ' passed')
}

async function main() {
  const browser = await chromium.launch({ executablePath: process.env.CHROME })
  try {
    for (const [w, h] of [
      [320, 640],
      [390, 844],
      [430, 932],
      [1280, 850],
    ])
      await test(browser, w, h)
  } finally {
    await browser.close()
  }
}
main().catch((e) => {
  console.error(e)
  process.exitCode = 1
})

const assert = require('node:assert/strict')
const path = require('node:path')
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core')

const origin = process.env.PEANUT_UI_URL
const directory = process.env.PEANUT_UI_SCREENSHOTS
const live = process.argv.includes('--live')
if (!/^http:\/\/(localhost|127\.0\.0\.1):(3000|13000)$/.test(origin || '')) {
  throw new Error('Use the configured local or QA instance')
}
if (live && !directory) throw new Error('Provide a screenshot directory for local acceptance')

async function main() {
  const browser = await chromium.launch({
    executablePath: process.env.PEANUT_TEST_CHROMIUM,
    args: ['--enable-webgl', '--use-angle=swiftshader', '--enable-unsafe-swiftshader'],
  })
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 }, reducedMotion: 'reduce' })
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  const capture = name => directory && (name !== '05-copilot' || live)
    && page.screenshot({ path: path.join(directory, 'ui-' + name + '.png') })
  try {
    await page.goto(origin + '/#/sensors')
    await page.getByRole('heading', { name: '传感器监测', exact: true }).waitFor()
    const navigation = page.getByRole('navigation', { name: '模块导航' })
    assert.equal(await navigation.locator('.forest-primary > a').count(), 5)
    assert.equal(await navigation.locator('.forest-subnav a').count(), 9)
    assert.equal(await page.locator('.bp-grid .patrol-tabs').count(), 0)
    assert.equal(await page.locator('.bp-grid select').count(), 0)
    await page.getByText('只读访问', { exact: true }).waitFor()
    await capture('01-sidebar')

    await page.goto(origin + '/#/fields')
    await page.locator('.maplibregl-canvas').waitFor()
    await page.getByText('天地图影像', { exact: true }).waitFor()
    await page.locator('.map-primary:not([disabled])').waitFor()
    const field = page.locator('.field-row').first()
    if (directory) await field.waitFor()
    if (await field.count()) {
      await field.click()
      await page.getByRole('complementary', { name: '地块详情' }).waitFor()
    }
    await page.waitForTimeout(1100)
    assert.equal(await page.locator('.bp-grid .topbar').count(), 0)
    const light = await page.locator('.field-sidebar').evaluate(node => getComputedStyle(node).backgroundColor)
    await capture('02-map-light')
    await page.getByRole('button', { name: '暗绿指挥模式' }).click()
    for (const selector of ['.bp-top', '.field-sidebar', '.map-key']) {
      const color = await page.locator(selector).evaluate(node => getComputedStyle(node).backgroundColor)
      assert.equal(color, 'rgba(12, 28, 21, 0.86)')
    }
    if (await page.locator('.field-detail').count()) {
      assert.equal(await page.locator('.field-detail').evaluate(node => getComputedStyle(node).backgroundColor), 'rgba(12, 28, 21, 0.86)')
    }
    assert.notEqual(light, 'rgba(12, 28, 21, 0.86)')
    await capture('03-map-dark')
    await page.getByRole('button', { name: '浅色地图' }).click()

    await navigation.getByRole('link', { name: '监测总览', exact: true }).click()
    await page.getByRole('heading', { name: '农业物联网监测中心' }).waitFor()
    await page.locator('.ops-kpi-icon').first().waitFor()
    assert.equal(await page.locator('.ops-kpi-icon').count(), 5)
    if (directory) {
      await page.locator('.ops-page .maplibregl-canvas').waitFor()
      await page.waitForTimeout(700)
    }
    await capture('04-iot-bento')

    const trigger = page.getByRole('button', { name: 'Agri-Copilot' })
    await trigger.focus()
    await page.keyboard.press('Control+k')
    const drawer = page.getByRole('dialog', { name: 'Agri-Copilot' })
    await drawer.waitFor()
    assert.equal(await drawer.locator('.copilot-prompts button').count(), 3)
    if (live) {
      const question = '花生花针期如何管理土壤墒情？请用一句话回答。'
      await drawer.getByRole('textbox', { name: '向农艺副驾驶提问' }).fill(question)
      const result = page.waitForResponse(response => response.url().endsWith('/api/knowledge/qa')
        && response.request().method() === 'POST', { timeout: 150000 })
      await drawer.getByRole('button', { name: '发送提问' }).click()
      const reply = await result
      assert.ok(reply.ok(), 'QA HTTP status ' + reply.status())
      assert.ok(reply.request().postDataJSON().fieldId, 'QA request omitted field context')
      const payload = (await reply.json()).data
      assert.ok(payload.answer && payload.sources.length, 'Expected a real answer with citations')
      await drawer.getByRole('list', { name: '引用来源' }).waitFor()
      console.log('Real Copilot reply, field context, citations and response time:',
        payload.fieldId, payload.sources.length, Math.round(reply.request().timing().responseEnd / 1000) + 's')
    }
    await capture('05-copilot')
    await page.keyboard.press('Escape')
    await drawer.waitFor({ state: 'hidden' })
    assert.equal(await trigger.evaluate(node => document.activeElement === node), true)
    for (const width of [1024, 390]) {
      await page.setViewportSize({ width, height: 900 })
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1))
    }
    assert.deepEqual(errors, [])
    console.log('Sidebar tree, map themes, Bento, Copilot and responsive checks passed')
  } catch (error) {
    await capture('diagnostic')
    throw error
  } finally {
    await browser.close()
  }
}

main().catch(error => { console.error(error); process.exitCode = 1 })

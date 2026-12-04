const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const { mkdir, readFile } = require('node:fs/promises')
const { resolve, join } = require('node:path')
const { randomUUID } = require('node:crypto')
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core')
const chooseOption = require('./element-select.cjs')

const origin = process.env.PEANUT_UI_URL || 'http://localhost:3000'
assert.match(origin, /^http:\/\/(localhost|127\.0\.0\.1):3000$/)
const root = resolve(__dirname, '..', '..')
const screenshots = resolve(process.env.PEANUT_UI_SCREENSHOTS || join(root, '.local/pest-acceptance'))
const fixture = '植保验收-' + randomUUID().slice(0, 8)
const geometry = { type: 'Polygon', coordinates: [[[116.686,35.718],[116.696,35.718],[116.696,35.726],
  [116.686,35.726],[116.686,35.718]]] }
const docker = (...args) => execFileSync('docker', ['compose', ...args], { cwd: root, encoding: 'utf8' }).trim()
const sql = command => docker('exec', '-T', 'postgres', 'sh', '-ec',
  'exec psql -X -U "$POSTGRES_USER" -d "$POSTGRES_DB" "$@"',
  'sh', '-qAt', '-v', 'ON_ERROR_STOP=1', '-c', command)

async function until(check, message, timeout = 45000) {
  const end = Date.now() + timeout
  while (Date.now() < end) {
    const result = await check()
    if (result) return result
    await new Promise(resolve => setTimeout(resolve, 400))
  }
  assert.fail(message)
}

async function run() {
  await mkdir(screenshots, { recursive: true })
  const browser = await chromium.launch({
    executablePath: process.env.PEANUT_TEST_CHROMIUM,
    args: ['--enable-webgl', '--use-angle=swiftshader', '--enable-unsafe-swiftshader'],
  })
  let field, flight, demo, signedIn = false, rawPath
  try {
    const context = await browser.newContext({ viewport: { width: 1600, height: 1100 }, reducedMotion: 'reduce' })
    const page = await context.newPage()
    const pageErrors = []
    page.on('pageerror', error => pageErrors.push(error.message))
    let token
    const api = async (method, path, body) => {
      const headers = { 'X-Peanut-Auth': '1', ...(token ? { Authorization: 'Bearer ' + token } : {}) }
      const response = await context.request.fetch(origin + '/api' + path, { method, data: body, headers, timeout: 35000 })
      const result = await response.json()
      assert.equal(response.status(), 200, method + ' ' + path + ' ' + result.msg)
      assert.equal(result.code, 200, path)
      return result.data
    }
    const session = await api('GET', '/auth/me')
    if (session.enabled) {
      const env = await readFile(join(root, '.env'), 'utf8').catch(() => '')
      const setting = key => env.match(new RegExp('^' + key + '=(.*)$', 'm'))?.[1]?.trim().replace(/^(['"])(.*)\1$/, '$2')
      const username = process.env.PEANUT_E2E_USERNAME || setting('AUTH_BOOTSTRAP_ADMIN_USERNAME') || 'admin'
      const password = process.env.PEANUT_E2E_PASSWORD || setting('AUTH_BOOTSTRAP_ADMIN_PASSWORD')
      assert.ok(password, 'Provide PEANUT_E2E_PASSWORD for authenticated acceptance')
      token = (await api('POST', '/auth/login', { username, password })).accessToken
      signedIn = true
    }
    field = await api('POST', '/fields', { name: fixture, geometry: JSON.stringify(geometry), variety: '花育25号', soilType: '沙壤土', sowDate: '2026-08-01' })
    assert.ok(Number.isSafeInteger(field.id))
    const catalog = await api('GET', '/pest/catalog')
    assert.equal(catalog.demoSamples.length, 8)
    const btn = (name, region = page) => region.getByRole('button', { name, exact: true })
    const capture = name => page.screenshot({ path: join(screenshots, name + '.png'), fullPage: true })
    const go = hash => page.goto(origin + '/' + hash)
    const box = page.locator('.pest-diagnosis .pest-overlay .pest-box')

    await go('#/pest?fieldId=' + field.id)
    await page.getByRole('heading', { name: '病虫害识别与智能防控' }).waitFor()
    await page.locator('.pest-sample-grid button').filter({ hasText: '叶斑病' }).click()
    await box.first().waitFor()
    await page.locator('.pest-diagnosis .pest-picture > img').waitFor()
    await page.locator('.pest-diagnosis .pest-advice').first().waitFor()
    demo = (await api('GET', '/pest/detections?fieldId=' + field.id)).content[0]
    assert.equal(demo.simulated, true)
    await page.locator('.pest-diagnosis .pest-box-list button').first().hover()
    await box.first().and(page.locator('.is-active')).waitFor()
    await btn('隐藏画框').click()
    await box.first().waitFor({ state: 'hidden' })
    await btn('显示画框').click()
    await box.first().waitFor()
    async function checkOverlay() {
      const imageBounds = await page.locator('.pest-diagnosis .pest-picture > img').boundingBox()
      const overlay = await page.locator('.pest-diagnosis .pest-overlay').boundingBox()
      for (const dimension of ['x', 'y', 'width', 'height']) {
        assert.ok(Math.abs(imageBounds[dimension] - overlay[dimension]) < 2, 'Overlay alignment: ' + dimension)
      }
    }
    await checkOverlay()
    await capture('01-ai-workbench')
    await page.setViewportSize({ width: 390, height: 900 })
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), 'Mobile workspace overflows')
    await checkOverlay()
    await page.setViewportSize({ width: 1600, height: 1100 })

    await btn('AI 深度问诊配药').click()
    const copilot = page.getByRole('dialog', { name: 'Agri-Copilot' })
    await copilot.waitFor()
    assert.match(await copilot.getByLabel('向农艺副驾驶提问').inputValue(), /演示样本.*叶斑病/)
    await btn('关闭 Copilot', copilot).click()
    await copilot.waitFor({ state: 'hidden' })

    const upload = page.locator('.pest-upload input[type=file]')
    const image = await context.request.get(origin + demo.imageUrl,
      { headers: token ? { Authorization: 'Bearer ' + token } : {} })
    assert.equal(image.status(), 200)
    const file = { name: 'pest-test.png', mimeType: 'image/png', buffer: await image.body() }
    await upload.setInputFiles(file)
    await page.getByAltText('待识别图片预览').waitFor()
    const submitUpload = () => Promise.all([
      page.waitForResponse(r => new URL(r.url()).pathname === '/api/pest/detect/upload'),
      btn('开始图片识别').click(),
    ]).then(([response]) => response)
    if (!catalog.ready && !catalog.demoMode) {
      assert.equal((await submitUpload()).status(), 503)
      await page.getByRole('alert').filter({ hasText: '实机模型权重待挂载' }).waitFor()
      // Replay a real simulated result to exercise browser upload success when local weights are absent.
      await page.route('**/api/pest/detect/upload', route => route.fulfill({ json: { code: 200, data: demo } }), { times: 1 })
      assert.equal((await submitUpload()).status(), 200)
    } else {
      assert.equal((await submitUpload()).status(), 200)
    }
    await box.first().waitFor()

    await btn('预警台账与专家复核').click()
    await btn('诊断详情', page.getByRole('row').filter({ hasText: '演示数据' }).first()).click()
    const detail = page.getByRole('dialog', { name: '诊断详情与专家复核' })
    await detail.getByRole('heading', { name: '预警去重流水' }).waitFor()
    await btn('专家复核', detail).click()
    const review = page.getByRole('dialog', { name: '专家复核', exact: true })
    await review.getByLabel('专家防治指导意见').fill('验收复核，建议巡查相邻植株')
    await chooseOption(page, review.getByLabel('严重度'), '重度')
    await btn('保存复核', review).click()
    await review.waitFor({ state: 'hidden' })
    await detail.getByText('验收复核，建议巡查相邻植株').waitFor()
    await detail.locator('.pest-picture > img').waitFor()
    await capture('02-ledger-expert-review')

    await detail.locator('.el-drawer__close-btn').click()
    await detail.waitFor({ state: 'hidden' })
    await btn('告警与维保待办').click()
    const pestNotification = page.locator('.notifications-pests').getByRole('link', { name: /叶斑病/ }).first()
    await pestNotification.click()
    await detail.getByRole('heading', { name: '影像检视' }).waitFor()
    await btn('记入打药农事并结案', detail).click()
    const treat = page.getByRole('dialog', { name: '记录打药农事' })
    assert.match(await treat.locator('textarea').inputValue(), /叶斑病/)
    await btn('保存记录', treat).click()
    await detail.getByText('已施药处置', { exact: true }).waitFor()
    const events = await api('GET', '/fields/' + field.id + '/events')
    assert.ok(events.content.some(event => event.eventType === 'spray' && event.remark.includes('叶斑病')))

    await go('#/fields?fieldId=' + field.id)
    await page.locator('.map-orb-btn').click()
    await btn('病虫害图层').click()
    assert.equal(await btn('病虫害图层').getAttribute('aria-pressed'), 'true')
    await page.locator('.map-orb-dot').waitFor()
    await page.getByRole('button', { name: '病虫害标记 · 叶斑病' }).first().click()
    const popup = page.locator('.pest-map-popup')
    await popup.locator('img').waitFor()
    assert.match(await popup.innerText(), /置信度 96\.0%/)
    await capture('03-map-pest-popup')
    await popup.getByRole('link', { name: '查看诊断详情' }).click()
    await detail.getByRole('heading', { name: '影像检视' }).waitFor()

    const task = Number(sql("INSERT INTO patrol_task(field_id,task_name,status) VALUES (" + field.id +
      ",'植保联动验收','paused') RETURNING id"))
    assert.ok(Number.isSafeInteger(task) && task > 0)
    flight = Number(sql("INSERT INTO patrol_flight(task_id,field_id,status) VALUES (" + task + ',' + field.id +
      ",'pending') RETURNING id"))
    assert.ok(Number.isSafeInteger(flight) && flight > 0)
    const response = await context.request.post('http://localhost:8001/ndvi/demo', { data: { geometry, flight_id: flight } })
    assert.equal(response.status(), 200)
    rawPath = (await response.json()).path
    assert.match(rawPath, new RegExp('^demo/' + flight + '-[a-f0-9]{32}\\.tif$'))
    sql("UPDATE patrol_flight SET status='processing',raw_image_path='" + rawPath + "' WHERE id=" + flight)
    await until(async () => (await api('GET', '/patrol/flights/' + flight)).status === 'done', 'NDVI processing did not finish')
    await until(() => Number(sql('SELECT count(*) FROM pest_detection WHERE flight_id=' + flight)) > 0,
      'Patrol did not automatically run pest detection')
    await go('#/patrol/missions?view=flights&fieldId=' + field.id + '&flightId=' + flight)
    await btn('扫描病虫害').first().waitFor()
    await capture('04-patrol-pest-scan')
    await btn('扫描病虫害').first().click()
    await detail.getByText('演示数据', { exact: true }).first().waitFor()
    assert.match(page.url(), /#\/pest\?detectionId=\d+/)
    assert.deepEqual(pageErrors, [])
    if (signedIn) await api('POST', '/auth/logout')
    console.log('Pest acceptance passed. Screenshots: ' + screenshots)
  } finally {
    try {
      if (!field) {
        const id = Number(sql("SELECT id FROM field WHERE name='" + fixture + "'"))
        if (id > 0) field = { id }
      }
      if (field?.id) {
        const id = Number(field.id)
        assert.ok(Number.isSafeInteger(id) && id > 0)
        if (flight && rawPath) {
          await until(() => sql("SELECT count(*) FROM patrol_flight WHERE id=" + flight + " AND status='processing'") === '0',
            'The fixture flight is still processing during cleanup', 35000).catch(error => console.warn(error.message))
        }
        // Scope every delete to the unique fixture field. Preserve the manifest until all files are removed.
        const match = "SELECT id FROM field WHERE id=" + id + " AND name='" + fixture + "'"
        const files = sql("SELECT replace(image_url,'/api/pest/images/','') FROM pest_detection WHERE field_id IN (" + match +
          ") UNION SELECT raw_image_path FROM patrol_flight WHERE field_id IN (" + match +
          ") UNION SELECT ndvi_image_path FROM patrol_flight WHERE field_id IN (" + match + ")").split(/\r?\n/).filter(Boolean)
        if (rawPath) files.push(rawPath)
        const entries = [...new Set(files)]
        docker('exec', '-T', 'ai-service', 'python', '-c', [
          'import os, re, sys', 'from pathlib import Path',
          'root = Path(os.environ["PATROL_IMAGE_DIRECTORY"]).resolve()',
          'for entry in sys.argv[1:]:',
          '    if re.fullmatch(r"(demo|ndvi)/[0-9]+-[a-f0-9]{32}\\.tif", entry):',
          '        candidates = [root / entry]',
          '    elif re.fullmatch(r"[a-f0-9-]{32,36}\\.(jpg|png|webp)", entry):',
          '        candidates = [root / "pest" / folder / entry for folder in ("uploads", "previews")]',
          '    else:',
          '        raise ValueError("Unexpected fixture asset path: " + entry)',
          '    for candidate in candidates:',
          '        if not candidate.resolve().is_relative_to(root): raise ValueError("Invalid path")',
          '        candidate.unlink(missing_ok=True)',
        ].join('\n'), ...entries)
        sql('BEGIN; DELETE FROM pest_detection WHERE field_id IN (' + match +
          '); DELETE FROM farm_event WHERE field_id IN (' + match +
          '); DELETE FROM patrol_flight WHERE field_id IN (' + match +
          '); DELETE FROM patrol_task WHERE field_id IN (' + match +
          "); DELETE FROM field WHERE id IN (" + match + '); COMMIT;')
        assert.equal(sql('SELECT count(*) FROM field WHERE id=' + id), '0')
      }
    } finally {
      await browser.close()
    }
  }
}
run().catch(error => { console.error(error); process.exitCode = 1 })

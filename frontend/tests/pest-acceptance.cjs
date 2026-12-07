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
const countRows = () => sql([
  'field', 'farm_event', 'patrol_device', 'patrol_task', 'patrol_flight', 'pest_detection', 'pest_alert_log', 'qa_log',
].map(table => "SELECT '" + table + "', count(*) FROM " + table).join(' UNION ALL '))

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
  const rowsBefore = countRows()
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
    const badge = page.locator('.notifications-trigger .bp-alert-count')
    const notificationData = await api('GET', '/iot/notifications?fieldId=' + field.id)
    const beforeCount = notificationData.alerts.length + notificationData.maintenance.length + (notificationData.pestAlerts?.length ?? 0)
    await until(async () => Number(await badge.innerText()) === beforeCount, 'Initial bell count mismatch')
    await btn('模型与训练中心').click()
    const model = page.getByRole('dialog', { name: '深度学习模型与主动学习中心' })
    await model.getByText(catalog.modelPath ?? '/app/weights/peanut_pest_v8.pt', { exact: true }).waitFor()
    await model.locator('.pest-class-grid li').nth(7).waitFor()
    await model.getByRole('heading', { name: '模型版本迭代消融表' }).waitFor()
    if (catalog.history?.length) await model.getByRole('cell', { name: catalog.history[0].modelArch, exact: true }).first().waitFor()
    else await model.getByText('暂无发布版本的消融记录。').waitFor()
    assert.deepEqual(await model.locator('.pest-class-grid code').allTextContents(), ['0','1','2','3','4','5','6','7'])
    if (!catalog.ready) await btn('复制三步命令', model).waitFor()
    await capture('05-model-training-center')
    await model.locator('.el-drawer__close-btn').click()
    if (!catalog.history?.length) {
      // Exercise the populated table with a browser-only contract fixture when no version has been published.
      await page.route('**/api/pest/catalog', route => route.fulfill({
        json: { code: 200, data: { ...catalog, history: [
          { version: 'acceptance-v1', modelArch: 'yolov8s', trainedAt: '2026-01-01T00:00:00Z' },
          { version: 'acceptance-v2', modelArch: 'yolo11s', trainedAt: '2026-01-02T00:00:00Z' },
        ] } },
      }), { times: 1 })
      await page.reload()
      await btn('模型与训练中心').click()
      await model.getByRole('cell', { name: 'yolo11s', exact: true }).waitFor()
      await model.locator('.el-drawer__close-btn').click()
      await page.reload()
    }
    await page.locator('.pest-sample-grid button').filter({ hasText: '叶斑病' }).click()
    await box.first().waitFor()
    assert.ok(await box.count() >= 2, 'Standard plant sample must have multiple boxes')
    await page.locator('.pest-diagnosis .pest-picture > img').waitFor()
    await page.locator('.pest-diagnosis .pest-advice').first().waitFor()
    await page.locator('.pest-diagnosis .pest-agronomic[data-prior=caution], .pest-diagnosis .pest-agronomic[data-prior=consistent]').waitFor()
    await page.locator('.pest-structure').getByText(/^病害 /).waitFor()
    await until(async () => Number(await badge.innerText()) === beforeCount + 1, 'Bell did not refresh after recognition', 5000)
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
    await page.getByRole('heading', { name: '视觉与农艺融合' }).waitFor()
    await btn('AI 关注热力图').click()
    await page.getByAltText('AI 视觉关注热力图').waitFor({ timeout: 90000 })
    await capture('08-explain-fusion')
    await btn('AI 关注热力图').click()
    await capture('01-ai-workbench')
    await page.setViewportSize({ width: 390, height: 900 })
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), 'Mobile workspace overflows')
    await checkOverlay()
    await page.setViewportSize({ width: 1600, height: 1100 })

    await chooseOption(page, page.getByLabel('全局地块'), '全部地块')
    await btn('AI 深度问诊配药').click()
    const copilot = page.getByRole('dialog', { name: 'Agri-Copilot' })
    await copilot.waitFor()
    const question = copilot.getByLabel('向农艺副驾驶提问')
    assert.match(await question.inputValue(), /演示样本.*叶斑病/)
    assert.ok(await question.evaluate(node => node === document.activeElement))
    await copilot.getByText('叶斑病与锈病在田间初期症状上如何快速区分？', { exact: true }).waitFor()
    await btn('关闭 Copilot', copilot).click()
    await copilot.waitFor({ state: 'hidden' })

    const upload = page.locator('.pest-upload input[type=file]')
    const image = await context.request.get(origin + demo.imageUrl,
      { headers: token ? { Authorization: 'Bearer ' + token } : {} })
    assert.equal(image.status(), 200)
    const file = { name: 'pest-test.png', mimeType: 'image/png', buffer: await image.body() }
    await upload.setInputFiles(file)
    await page.getByAltText('待识别图片预览').waitFor()
    await page.getByText(file.name, { exact: true }).waitFor()
    await btn('清除重选').click()
    await page.getByAltText('待识别图片预览').waitFor({ state: 'hidden' })
    await upload.setInputFiles(file)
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
    await page.locator('.pest-diagnosis .pest-picture > img').waitFor()
    assert.ok(await page.locator('.pest-diagnosis').getByText(/个目标/).isVisible())

    await btn('监测趋势与台账').click()
    await page.getByRole('img', { name: '近 14 天病害和虫害记录数折线图' }).locator('svg').waitFor()
    const monitoring = await api('GET', '/pest/overview?fieldId=' + field.id)
    assert.equal(monitoring.monitoringTrend.dailySeries.length, 14)
    await capture('07-monitoring-trend')
    await page.getByText('识别时间', { exact: true }).waitFor()
    await btn('重置筛选').click()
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
    await until(async () => Number(await badge.innerText()) === beforeCount, 'Bell did not refresh after treatment', 5000)
    const events = await api('GET', '/fields/' + field.id + '/events')
    assert.ok(events.content.some(event => event.eventType === 'spray' && event.remark.includes('叶斑病')))

    await detail.getByRole('link', { name: '地图查看落点' }).click()
    await page.waitForURL('**/#/fields?fieldId=' + field.id + '&pests=1')
    await page.locator('.map-orb-dot').waitFor()
    await page.locator('.map-orb-btn').click()
    assert.equal(await btn('病虫害图层').getAttribute('aria-pressed'), 'true')
    await page.locator('.map-orb-dot').waitFor({ state: 'hidden' })
    await page.locator('.map-orb-btn').click()
    await page.locator('.map-orb-dot').waitFor()
    await page.getByRole('button', { name: '病虫害标记 · 叶斑病' }).first().click()
    const popup = page.locator('.pest-map-popup')
    await popup.locator('img').waitFor()
    await popup.hover()
    assert.equal(await page.locator('.map-hover-card').count(), 0)
    const popupText = await popup.innerText()
    assert.ok(demo.detections.some(box => popupText.includes('置信度 ' + (box.confidence * 100).toFixed(1) + '%')))
    await capture('03-map-pest-popup')
    await popup.getByRole('link', { name: /查看诊断详情/ }).click()
    await detail.getByRole('heading', { name: '影像检视' }).waitFor()

    const correction = await api('POST', '/pest/detect/demo', { fieldId: field.id, demoSample: catalog.demoSamples[1].key, placeOnField: true })
    sql("UPDATE pest_detection SET detections='[]'::jsonb, is_simulated=false, severity='none', source='manual_upload' WHERE id=" + correction.id + ' AND field_id=' + field.id)
    await go('#/pest?detectionId=' + correction.id)
    await detail.getByText('0 个目标', { exact: false }).waitFor()
    await btn('AI 深度问诊配药', detail).click()
    await copilot.waitFor()
    assert.match(await question.inputValue(), /AI 未检出目标/)
    await btn('关闭 Copilot', copilot).click()
    await btn('专家复核', detail).click()
    await chooseOption(page, review.getByLabel('复核结论'), '人工改判')
    await chooseOption(page, review.getByLabel('改判类别'), '白绢病')
    await chooseOption(page, review.getByLabel('严重度'), '重度')
    await btn('保存复核', review).click()
    await detail.getByText('人工改判：白绢病').waitFor()
    await btn('AI 深度问诊配药', detail).click()
    await copilot.waitFor()
    assert.match(await question.inputValue(), /经专家改判为白绢病/)
    await btn('关闭 Copilot', copilot).click()
    await btn('记入打药农事并结案', detail).click()
    assert.match(await treat.locator('textarea').inputValue(), /白绢病/)
    await btn('保存记录', treat).click()
    await detail.getByText('已施药处置', { exact: true }).waitFor()
    await btn('删除', detail).click()
    await page.getByText('确认永久删除这条实拍识别记录、原图及关联预警流水？此操作不可恢复', { exact: true }).waitFor()
    await btn('确认删除').click()
    await detail.waitFor({ state: 'hidden' })
    assert.equal(sql('SELECT count(*) FROM pest_detection WHERE id=' + correction.id), '0')
    const deletedImage = await context.request.get(origin + correction.imageUrl, {
      headers: token ? { Authorization: 'Bearer ' + token } : {},
    })
    assert.equal(deletedImage.status(), 404)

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

    const replay = key => api('POST', '/pest/detect/demo', { fieldId: field.id, demoSample: key, placeOnField: true })
    const first = await replay(catalog.demoSamples[0].key)
    const second = await replay(catalog.demoSamples[0].key)
    sql("UPDATE pest_detection SET is_simulated=false, image_phash='0101010101010101', uncertainty_score=.99, " +
      "fusion_result=COALESCE(fusion_result,'{}'::jsonb)||'{\"agronomicConflict\":true}'::jsonb " +
      "WHERE field_id=" + field.id + ' AND id IN (' + first.id + ',' + second.id + ')')
    await go('#/pest?fieldId=' + field.id)
    await page.getByRole('button', { name: /^优先复核队列/ }).click()
    const queue = page.locator('.pest-queue-item').filter({ hasText: /相似连拍/ }).first()
    await queue.waitFor()
    const pending = await api('GET', '/pest/review-queue?fieldId=' + field.id)
    const pair = pending.find(row => [first.id, second.id].includes(row.id))
    assert.ok(pair?.similarIds.some(id => [first.id, second.id].includes(id) && id !== pair.id))
    await capture('09-priority-queue')
    await btn('精修框并复核', queue).click()
    const canvas = review.locator('.pest-annotator-image > svg[aria-label="目标框标注画布"]')
    await canvas.waitFor()
    await canvas.scrollIntoViewIfNeeded()
    const bounds = await canvas.boundingBox()
    const initial = await canvas.locator('g').count()
    await page.mouse.move(bounds.x + bounds.width * .65, bounds.y + bounds.height * .25)
    await page.mouse.down()
    await page.mouse.move(bounds.x + bounds.width * .84, bounds.y + bounds.height * .43, { steps: 7 })
    await page.mouse.up()
    await canvas.locator('g').nth(initial).waitFor()
    await capture('10-expert-annotator')
    await btn('保存复核', review).click()
    await review.waitFor({ state: 'hidden' })
    const revised = await api('GET', '/pest/detections/' + pair.id)
    assert.equal(revised.detection.expertBoxes.length, initial + 1)
    assert.equal(revised.detection.expertBoxes.at(-1).source, 'expert_added')

    const followup = pair.id === first.id ? second : first
    sql("UPDATE pest_detection SET created_at=now()-interval '4 days', treated_at=now()-interval '3 days'," +
      " handling_status='treated' WHERE id=" + pair.id + ' AND field_id=' + field.id)
    await go('#/pest?detectionId=' + followup.id)
    await detail.getByRole('heading', { name: '施药防效量化对比' }).waitFor()
    await capture('11-treatment-efficacy')

    sql("UPDATE pest_detection SET ndvi_stress_zones='[{\"needsGroundCheck\":true,\"meanNdvi\":0.22,\"areaMu\":0.8," +
      "\"geoLocation\":{\"lat\":35.723,\"lng\":116.692}}]'::jsonb WHERE field_id=" + field.id + " AND source='flight'")
    sql("INSERT INTO patrol_device(device_type,device_sn,device_name,field_id,online,last_seen_at,latest_metrics)" +
      " VALUES('weather_station','" + fixture + "','验收气象站'," + field.id + ",true,now()," +
      "jsonb_build_object('wind_direction_deg',jsonb_build_object('value',270,'quality','good','timestamp',now())," +
      "'wind_speed_m_s',jsonb_build_object('value',4,'quality','good','timestamp',now())))")
    const spread = await api('GET', '/pest/detections/spread-risk?fieldId=' + field.id)
    const downwind = spread.sectors.find(sector => sector.id === followup.id)
    assert.equal(downwind?.centerAngle, 90)
    await go('#/fields?fieldId=' + field.id + '&pests=1&lat=' + downwind.lat + '&lng=' + downwind.lng)
    await page.locator('.map-orb-btn').click()
    const [spreadResponse] = await Promise.all([
      page.waitForResponse(response => response.url().includes('/detections/spread-risk')),
      btn('风向传播扇区').click(),
    ])
    assert.equal((await spreadResponse.json()).data.sectors.length, spread.sectors.length)
    await page.locator('.map-orb-btn').click()
    const ground = page.getByRole('button', { name: '待地面复核', exact: true }).first()
    await ground.waitFor()
    const mapBounds = await page.locator('.map-canvas canvas.maplibregl-canvas').boundingBox()
    const windPopup = page.locator('.pest-risk-popup').getByText(/下风向排查/)
    await until(async () => {
      if (await windPopup.isVisible()) return true
      await page.mouse.click(mapBounds.x + mapBounds.width / 2 + 65, mapBounds.y + mapBounds.height / 2)
      return false
    }, 'Wind polygon did not open its popup', 9000)
    await capture('12-map-wind-sector')
    await page.locator('.pest-map-popup-shell .maplibregl-popup-close-button').click()
    await ground.click()
    const groundPopup = page.locator('.pest-risk-popup')
    await groundPopup.getByText('平均 NDVI 0.22').waitFor()
    await capture('14-map-ndvi-ground-check')
    await groundPopup.getByRole('link', { name: /上传近景复核照/ }).click()
    await page.waitForURL(/capture=1/)
    await page.getByText(/35\.723/).first().waitFor()

    if (catalog.ready) {
      const clip = docker('exec', '-T', 'ai-service', 'python', '-c', [
        'import base64, cv2, os, tempfile, numpy as np',
        'with tempfile.TemporaryDirectory() as folder:',
        '    path = os.path.join(folder, "acceptance.mp4")',
        '    writer = cv2.VideoWriter(path, cv2.VideoWriter_fourcc(*"mp4v"), 5, (320, 240))',
        '    for i in range(15):',
        '        frame = np.full((240, 320, 3), (39, 90, 55), np.uint8)',
        '        cv2.ellipse(frame, (120+i, 105), (67, 38), 15, 0, 360, (58, 140, 67), -1)',
        '        writer.write(frame)',
        '    writer.release()',
        '    with open(path, "rb") as stream: print(base64.b64encode(stream.read()).decode())',
      ].join('\n'))
      await btn('短视频巡田').click()
      await upload.setInputFiles({ name: 'acceptance.mp4', mimeType: 'video/mp4', buffer: Buffer.from(clip, 'base64') })
      await btn('开始视频巡田').click()
      await page.getByRole('heading', { name: '短视频巡田摘要' }).waitFor({ timeout: 120000 })
      await capture('13-video-summary')
    } else {
      console.log('Video browser check requires mounted peanut weights.')
    }
    assert.deepEqual(pageErrors, [])
    if (signedIn) await api('POST', '/auth/logout')
    if (process.env.PEANUT_E2E_AUTH_BACKEND) await checkAuthenticatedExport(browser)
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
        const heatmaps = sql("SELECT 'heatmap/'||id||'.png' FROM pest_detection WHERE field_id IN (" + match + ")")
          .split(/\r?\n/).filter(Boolean)
        files.push(...heatmaps)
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
          '    elif re.fullmatch(r"heatmap/[0-9]+\\.png", entry):',
          '        candidates = [root / "pest" / "heatmaps" / Path(entry).name]',
          '    else:',
          '        raise ValueError("Unexpected fixture asset path: " + entry)',
          '    for candidate in candidates:',
          '        if not candidate.resolve().is_relative_to(root): raise ValueError("Invalid path")',
          '        candidate.unlink(missing_ok=True)',
          '        assert not candidate.exists(), candidate',
        ].join('\n'), ...entries)
        sql('BEGIN; DELETE FROM pest_detection WHERE field_id IN (' + match +
          '); DELETE FROM farm_event WHERE field_id IN (' + match +
          '); DELETE FROM patrol_flight WHERE field_id IN (' + match +
          '); DELETE FROM patrol_task WHERE field_id IN (' + match +
          "); DELETE FROM patrol_device WHERE field_id IN (" + match + "); DELETE FROM field WHERE id IN (" + match + '); COMMIT;')
        assert.equal(sql('SELECT count(*) FROM field WHERE id=' + id), '0')
      }
      assert.equal(countRows(), rowsBefore, 'Business table counts changed during browser acceptance')
      console.log('Business table counts match before and after acceptance')
    } finally {
      await browser.close()
    }
  }
}

async function checkAuthenticatedExport(browser) {
  const backend = new URL(process.env.PEANUT_E2E_AUTH_BACKEND)
  assert.equal(backend.hostname, '127.0.0.1', 'Authenticated acceptance requires a loopback test backend')
  assert.notEqual(backend.port, '8080', 'Authenticated acceptance requires an isolated backend')
  const context = await browser.newContext({ viewport: { width: 1440, height: 1200 }, acceptDownloads: true })
  const page = await context.newPage()
  let field, detection, token
  const headers = () => ({ 'X-Peanut-Auth': '1', ...(token ? { Authorization: 'Bearer ' + token } : {}) })
  const api = async (method, path, data) => {
    const response = await context.request.fetch(new URL('/api' + path, backend).href, { method, data, headers: headers() })
    const result = await response.json()
    assert.equal(response.status(), 200, method + ' ' + path + ' ' + result.msg)
    return result.data
  }
  try {
    await context.route(origin + '/api/**', async route => {
      const request = new URL(route.request().url())
      const response = await route.fetch({ url: new URL(request.pathname + request.search, backend).href })
      await route.fulfill({ response })
    })
    assert.equal((await api('GET', '/auth/me')).enabled, true)
    const credentials = { username: process.env.PEANUT_E2E_USERNAME, password: process.env.PEANUT_E2E_PASSWORD }
    await page.goto(origin + '/#/pest')
    await page.getByLabel('用户名').fill(credentials.username)
    await page.getByLabel('密码').fill(credentials.password)
    const login = page.waitForResponse(response => response.url().endsWith('/api/auth/login'))
    await page.getByRole('button', { name: '登录', exact: true }).click()
    token = (await (await login).json()).data.accessToken
    assert.ok(token)
    field = await api('POST', '/fields', { name: fixture, geometry: JSON.stringify(geometry), variety: '花育25号', soilType: '沙壤土' })
    const catalog = await api('GET', '/pest/catalog')
    detection = await api('POST', '/pest/detect/demo', { fieldId: field.id, demoSample: catalog.demoSamples[0].key })
    await api('POST', '/pest/detections/' + detection.id + '/expert', { status: 'rejected' })
    await page.getByRole('button', { name: '模型与训练中心', exact: true }).click()
    const drawer = page.getByRole('dialog', { name: '深度学习模型与主动学习中心' })
    await drawer.getByRole('heading', { name: '专家复核主动学习数据集' }).waitFor()
    await until(async () => (await drawer.locator('.pest-review-counts strong').allTextContents()).join(',') === '0,1', 'Incorrect review counts')
    await drawer.getByText('包含演示复核样本（仅用于格式联调）', { exact: true }).click()
    const button = drawer.getByRole('button', { name: '导出 YOLO 训练集 (.zip)' })
    const [download] = await Promise.all([page.waitForEvent('download'), button.click()])
    assert.equal(download.suggestedFilename(), 'peanut-pest-active-learning.zip')
    const zip = await readFile(await download.path())
    assert.equal(zip.subarray(0, 4).toString('hex'), '504b0304')
    assert.ok(zip.includes(Buffer.from('labels/' + detection.id + '.txt')))
    await page.screenshot({ path: join(screenshots, '06-admin-dataset-export.png'), fullPage: true })
    console.log('Authenticated admin ZIP download passed')
  } finally {
    try {
      if (detection) await api('DELETE', '/pest/detections/' + detection.id)
      if (field) await api('DELETE', '/fields/' + field.id)
      if (token) await api('POST', '/auth/logout')
    } finally { await context.close() }
  }
}
run().catch(error => { console.error(error); process.exitCode = 1 })

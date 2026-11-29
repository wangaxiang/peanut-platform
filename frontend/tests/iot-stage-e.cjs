const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core')

const { PEANUT_PATROL_TEST_URL: origin, PEANUT_PATROL_TEST_TOKEN: token,
  PEANUT_PATROL_TEST_AI_CONTAINER: container } = process.env
if (process.env.PEANUT_DISPOSABLE_PATROL_TEST !== 'true' || !origin || !token || !container?.startsWith('peanut-device-qa-')) {
  throw new Error('Specify the isolated patrol test environment')
}
function fixture(name) {
  return JSON.parse(execFileSync('docker', ['exec', container, 'cat', '/tmp/' + name + '-fixture.json'], { encoding: 'utf8' }))
}
const legacy = fixture('iot-stage-e')
const monitor = fixture('iot-stage-d')

function heartbeat(device) {
  execFileSync('docker', ['exec', container, 'python', '-c',
    'from paho.mqtt.publish import single; import sys; single(sys.argv[1],sys.argv[2],qos=1,hostname="emqx")',
    device.deviceType + '/' + device.deviceSn + '/status', '{"phase":"idle"}'])
}

async function main() {
  const browser = await chromium.launch({ executablePath: process.env.PEANUT_TEST_CHROMIUM,
    args: ['--enable-webgl', '--use-angle=swiftshader', '--enable-unsafe-swiftshader'] })
  const page = await browser.newPage({ viewport: { width: 1440, height: 950 }, timezoneId: 'Asia/Shanghai', reducedMotion: 'reduce' })
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  try {
    await page.goto(origin + '/#/patrol')
    await page.getByRole('heading', { name: '智能巡田', exact: true }).waitFor()
    assert.equal(await page.getByRole('button', { name: '核对历史任务' }).count(), 0)
    await page.getByRole('button', { name: '访问权限', exact: true }).click()
    const access = page.getByRole('dialog', { name: '设备访问权限' })
    await access.getByLabel('访问令牌').fill(token)
    await access.getByRole('button', { name: '应用权限' }).click()
    await page.getByRole('button', { name: '核对历史任务' }).click()
    const review = page.getByRole('dialog', { name: '核对历史巡田任务' })
    const row = review.getByRole('row').filter({ hasText: legacy.name + '-browser' })
    assert.match(await row.textContent(), new RegExp(legacy.dock.deviceSn))
    heartbeat(legacy.dock)
    heartbeat(legacy.drone)
    await row.getByRole('button', { name: '核对并绑定' }).click()
    assert(await review.getByRole('button', { name: '确认绑定' }).isDisabled())
    const drone = review.getByRole('combobox', { name: '选择核对后的无人机' })
    await review.locator('.el-select').click()
    await drone.fill(legacy.drone.deviceSn)
    await page.getByRole('option', { name: new RegExp(legacy.drone.deviceSn) }).click()
    const updated = page.waitForResponse(r => r.ok() && r.request().method() === 'PUT'
      && new URL(r.url()).pathname === '/api/patrol/tasks/' + legacy.taskId + '/drone')
    await review.getByRole('button', { name: '确认绑定' }).click()
    assert.equal((await (await updated).json()).data.droneDeviceId, legacy.drone.id)
    await row.waitFor({ state: 'detached' })
    await page.keyboard.press('Escape')
    await review.waitFor({ state: 'hidden' })

    await page.goto(origin + '/#/patrol/alerts?alertId=' + monitor.alert.id)
    let drawer = page.getByRole('dialog', { name: '告警详情' })
    const deviceLink = drawer.getByRole('link', { name: monitor.simulated.deviceName, exact: true })
    await deviceLink.click()
    await page.getByRole('heading', { name: monitor.simulated.deviceName, exact: true }).waitFor()
    await page.getByRole('tab', { name: '告警', exact: true, selected: true }).waitFor()
    await page.goto(origin + '/#/patrol/alerts?alertId=' + monitor.alert.id)
    drawer = page.getByRole('dialog', { name: '告警详情' })
    await drawer.getByRole('link', { name: monitor.fieldName, exact: true }).click()
    await page.getByRole('complementary', { name: '地块详情' }).getByRole('heading', { name: monitor.fieldName }).waitFor()
    const layer = page.getByRole('button', { name: '设备图层', exact: true })
    assert.equal(await layer.getAttribute('aria-pressed'), 'true')
    const marker = page.locator('.map-canvas .iot-map-marker[data-device-id="' + monitor.simulated.id + '"]')
    await marker.waitFor()
    assert.equal(await marker.getAttribute('data-source'), 'field')
    await marker.click()
    await page.getByText('地块参考位置', { exact: false }).waitFor()
    const popup = page.locator('.field-device-popup')
    assert.equal(await popup.getByRole('link', { name: '查看设备详情' }).getAttribute('href'),
      '#/patrol/devices/' + monitor.simulated.id)
    await popup.getByRole('link', { name: '查看历史曲线' }).click()
    await page.getByRole('img', { name: /传感器历史曲线/ }).waitFor({ timeout: 20000 })
    await page.getByRole('tab', { name: '概览', exact: true }).click()
    await page.getByRole('link', { name: monitor.fieldName, exact: true }).click()
    await marker.waitFor()
    await layer.click()
    await marker.waitFor({ state: 'detached' })

    await page.evaluate(({ id, field }) => sessionStorage.setItem('peanut.telemetry.preferences',
      JSON.stringify({ selections: [id], field, metrics: ['soil_temp_c'], preset: '24h' })),
    { id: monitor.simulated.id, field: monitor.fieldId })
    await page.goto(origin + '/#/sensors')
    const card = page.getByRole('region', { name: '实时指标' }).locator('.telemetry-card').first()
    await card.getByText(monitor.simulated.deviceName, { exact: false }).waitFor()
    await card.getByRole('link', { name: '历史曲线', exact: true }).click()
    await page.getByRole('img', { name: /传感器历史曲线/ }).waitFor({ timeout: 20000 })

    await page.getByRole('link', { name: '监测总览', exact: true }).click()
    await page.getByRole('link', { name: '在农田地图查看设备图层' }).click()
    assert.equal(await layer.getAttribute('aria-pressed'), 'true')
    await page.setViewportSize({ width: 390, height: 844 })
    await page.goto(origin + '/#/fields?fieldId=' + monitor.fieldId + '&devices=1')
    await layer.waitFor()
    await marker.waitFor()
    assert((await layer.boundingBox()).height >= 44)
    assert((await marker.boundingBox()).height >= 44)
    await marker.click()
    await popup.getByRole('link', { name: '查看历史曲线' }).click()
    await page.getByRole('img', { name: /传感器历史曲线/ }).waitFor({ timeout: 20000 })
    assert.deepEqual(errors, [])
    console.log('Browser: explicit legacy review, alert/device/field links, shared markers, live-card history and mobile targets passed.')
  } catch (error) {
    if (process.env.PEANUT_TEST_SCREENSHOT) await page.screenshot({ path: process.env.PEANUT_TEST_SCREENSHOT })
    throw error
  } finally {
    await browser.close()
  }
}

main().catch(error => { console.error(error); process.exitCode = 1 })

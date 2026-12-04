const assert = require('node:assert/strict')
const path = require('node:path')
const { chromium, request } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core')

const origin = process.env.PEANUT_STAGE05_URL
const password = process.env.STAGE05_ADMIN_PASSWORD
if (!/^http:\/\/127\.0\.0\.1:1300[01]$/.test(origin || '') || !password) throw new Error('Set the isolated Stage 0.5 test environment')
const screenshotDir = process.env.PEANUT_STAGE05_SCREENSHOTS
const headers = { 'X-Peanut-Auth': '1' }
const loginData = { username: 'admin', password }

async function checkSession() {
  const api = await request.newContext({ baseURL: origin })
  try {
    assert.equal((await api.get('/api/fields')).status(), 401)
    assert.equal((await api.post('/api/auth/login', { data: loginData })).status(), 403)
    const response = await api.post('/api/auth/login', { data: loginData, headers })
    assert.equal(response.status(), 200)
    const cookie = response.headers()['set-cookie']
    assert.match(cookie, /HttpOnly/i)
    assert.match(cookie, /SameSite=Lax/i)
    const payload = (await response.json()).data
    const jwt = JSON.parse(Buffer.from(payload.accessToken.split('.')[1], 'base64url').toString())
    assert.equal(jwt.exp - jwt.iat, 7200)
    const bearer = { Authorization: 'Bearer ' + payload.accessToken }
    assert.equal((await api.get('/api/auth/me', { headers: bearer })).status(), 200)
    const fields = (await (await api.get('/api/fields', { headers: bearer })).json()).data.content
    if (!fields.some(field => field.name === '隔离验收地块')) {
      const geometry = { type: 'Polygon', coordinates: [
        [[115.607, 36.139], [115.608, 36.139], [115.608, 36.140], [115.607, 36.140], [115.607, 36.139]],
      ] }
      assert.equal((await api.post('/api/fields', { headers: bearer, data: {
        name: '隔离验收地块', variety: '花育25号', geometry: JSON.stringify(geometry),
      } })).status(), 200)
    }
    const rotated = await api.post('/api/auth/refresh', { headers })
    assert.equal(rotated.status(), 200)
    const successor = (await rotated.json()).data.accessToken
    assert.notEqual(successor, payload.accessToken)
    const replay = await api.post('/api/auth/refresh', { headers: { ...headers, Cookie: cookie.split(';')[0] } })
    assert.equal(replay.status(), 401)
    assert.equal((await api.get('/api/fields', { headers: { Authorization: 'Bearer ' + successor } })).status(), 401)
  } finally {
    await api.dispose()
  }
}

async function checkBrowser() {
  const browser = await chromium.launch({
    executablePath: process.env.PEANUT_TEST_CHROMIUM,
    args: ['--enable-webgl', '--use-angle=swiftshader', '--enable-unsafe-swiftshader'],
  })
  const page = await browser.newPage({ viewport: { width: 1440, height: 960 }, reducedMotion: 'reduce' })
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  let connections = 0
  let subscriptions = 0
  page.on('websocket', socket => {
    if (!socket.url().endsWith('/ws/iot')) return
    socket.on('framereceived', frame => { if (String(frame.payload).startsWith('CONNECTED')) connections++ })
    socket.on('framesent', frame => { if (String(frame.payload).startsWith('SUBSCRIBE')) subscriptions++ })
  })
  await page.addInitScript(() => {
    const OriginalSocket = window.WebSocket
    window.WebSocket = class extends OriginalSocket {
      constructor(...args) {
        super(...args)
        if (String(args[0]).endsWith('/ws/iot')) window.__qaTelemetrySocket = this
      }
    }
  })
  const capture = async name => {
    if (screenshotDir) await page.screenshot({ path: path.join(screenshotDir, name + '.png'), fullPage: true })
  }
  try {
    await page.goto(origin + '/#/fields')
    await page.getByRole('heading', { name: '登录工作台' }).waitFor()
    await capture('stage-05-login-1440')
    await page.getByLabel('用户名').fill('admin')
    await page.getByLabel('密码').fill(password)
    await page.getByRole('button', { name: '登录', exact: true }).click()
    const copilot = page.getByRole('button', { name: 'Agri-Copilot' })
    await copilot.waitFor()
    assert.equal(await page.evaluate(() => document.cookie.includes('refresh_token')), false)

    const refresh = page.waitForResponse(response => response.url().endsWith('/api/auth/refresh') && response.status() === 200)
    await page.reload()
    await refresh
    await copilot.waitFor()
    const fieldSwitch = page.getByRole('combobox', { name: '全局地块' })
    await fieldSwitch.click()
    await page.getByRole('option', { name: '隔离验收地块', exact: true }).click()
    await page.waitForURL(/#\/fields\?fieldId=\d+$/)
    await page.getByRole('button', { name: '暗绿指挥模式' }).click()
    assert.equal(await page.getByRole('button', { name: '浅色地图' }).getAttribute('aria-pressed'), 'true')
    await capture('stage-05-dark-map-1440')
    await page.getByRole('button', { name: '浅色地图' }).click()

    await copilot.focus()
    await page.keyboard.press('Control+k')
    await page.getByRole('dialog', { name: 'Agri-Copilot' }).waitFor()
    await capture('stage-05-copilot-1440')
    await page.keyboard.press('Escape')
    assert.equal(await copilot.evaluate(node => document.activeElement === node), true)

    for (const width of [1440, 1024, 390]) {
      await page.setViewportSize({ width, height: 900 })
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), 'horizontal overflow at ' + width)
      const links = page.getByRole('navigation', { name: '模块导航' }).locator('.forest-primary > a')
      assert.equal(await links.count(), 5)
      for (const link of await links.all()) {
        const box = await link.boundingBox()
        assert.ok(box && box.height >= 44 && box.height <= 65 && box.y + box.height < 780, 'navigation layout at ' + width)
      }
      await capture('stage-05-light-map-' + width)
    }

    await page.goto(origin + '/#/patrol/alerts')
    await page.waitForFunction(() => window.__qaTelemetrySocket?.readyState === WebSocket.OPEN)
    const waitForCounts = async (n) => {
      const deadline = Date.now() + 10000
      while (connections < n || subscriptions < n) {
        if (Date.now() >= deadline) throw new Error('STOMP did not connect and subscribe ' + n + ' times')
        await new Promise(resolve => setTimeout(resolve, 100))
      }
    }
    await waitForCounts(1)
    await page.evaluate(() => window.__qaTelemetrySocket.close())
    await waitForCounts(2)
    await page.getByRole('button', { name: '退出登录' }).click()
    await page.getByRole('heading', { name: '登录工作台' }).waitFor()
    assert.deepEqual(errors, [])
  } catch (error) {
    await capture('stage-05-browser-failure')
    throw error
  } finally {
    await browser.close()
  }
}

checkSession().then(checkBrowser).then(() => console.log('Stage 0.5 authentication, F5, STOMP and responsive browser checks passed'))
  .catch(error => { console.error(error); process.exitCode = 1 })

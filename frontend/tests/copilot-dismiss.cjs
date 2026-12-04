const assert = require('node:assert/strict')
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core')

const origin = process.env.PEANUT_UI_URL || 'http://localhost:3000'
if (!/^http:\/\/(localhost|127\.0\.0\.1):(3000|13000)$/.test(origin)) throw new Error('Use the local or QA instance')

async function verify(browser, reducedMotion, dismiss, disableAnimation = false) {
  const page = await browser.newPage({ reducedMotion })
  try {
    await page.route('**/api/knowledge/qa/stream', route => route.fulfill({
      contentType: 'text/event-stream',
      body: 'event: done\ndata: ' + JSON.stringify({ id: 1, question: '验收提问', answer: '验收答复。', sources: [] }) + '\n\n',
    }))
    await page.goto(origin + '/#/knowledge')
    const trigger = page.getByRole('button', { name: 'Agri-Copilot' })
    await trigger.click()
    const drawer = page.getByRole('dialog', { name: 'Agri-Copilot' })
    await drawer.getByRole('textbox', { name: '向农艺副驾驶提问' }).fill('验收提问')
    await drawer.getByRole('button', { name: '发送提问' }).click()
    await drawer.getByText('验收答复。', { exact: true }).waitFor()
    await drawer.evaluate(panel => Promise.allSettled(panel.getAnimations().map(animation => animation.finished)))
    if (disableAnimation) await page.addStyleTag({ content: '.bp-drawer { animation: none !important; }' })

    await dismiss(page, drawer)
    await drawer.waitFor({ state: 'hidden', timeout: 2000 })
    assert.equal(await page.locator('dialog.bp-drawer').evaluate(panel => panel.open || panel.matches(':modal')), false)
    await page.waitForFunction(() => document.activeElement?.textContent.includes('Agri-Copilot'))
    await page.getByRole('link', { name: '知识库管理', exact: true }).click({ timeout: 2000 })
    await page.waitForURL('**/#/knowledge/chunks')
  } finally {
    await page.close()
  }
}

async function main() {
  const browser = await chromium.launch({ executablePath: process.env.PEANUT_TEST_CHROMIUM })
  try {
    await verify(browser, 'no-preference', (_, drawer) => drawer.getByRole('button', { name: '关闭 Copilot' }).click())
    await verify(browser, 'no-preference', page => page.keyboard.press('Escape'), true)
    await verify(browser, 'reduce', page => page.keyboard.press('Control+k'))
    console.log('Copilot dismissal releases the modal and restores page interaction after an answer')
  } finally {
    await browser.close()
  }
}

main().catch(error => { console.error(error); process.exitCode = 1 })

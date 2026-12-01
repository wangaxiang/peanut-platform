const assert = require('node:assert/strict')
const chooseOption = require('./element-select.cjs')
const { execFileSync } = require('node:child_process')
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core')

const origin=process.env.PEANUT_PATROL_TEST_URL
const container=process.env.PEANUT_PATROL_TEST_AI_CONTAINER
const token=process.env.PEANUT_PATROL_TEST_TOKEN
if(process.env.PEANUT_DISPOSABLE_PATROL_TEST!=='true'||!origin||!container?.startsWith('peanut-device-qa-')||!token) {
  throw new Error('Specify the isolated patrol test environment and its administrator token')
}
const fixture=JSON.parse(execFileSync('docker',['exec',container,'cat','/tmp/iot-stage-c-fixture.json'],{encoding:'utf8'}))

async function main() {
  const browser=await chromium.launch({executablePath:process.env.PEANUT_TEST_CHROMIUM})
  const page=await browser.newPage({viewport:{width:1440,height:950},timezoneId:'Asia/Shanghai',reducedMotion:'reduce'})
  const errors=[]
  const frames=[]
  page.on('pageerror',error=>errors.push(error.message))
  page.on('websocket',socket=>socket.on('framereceived',event=>frames.push(String(event.payload))))
  const title=fixture.battery.title
  const row=()=>page.locator('.alert-row').filter({hasText:title})
  async function detail() {
    await row().getByRole('button',{name:'查看 '+title,exact:true}).click()
    const drawer=page.getByRole('dialog',{name:'告警详情'})
    await drawer.getByRole('heading',{name:title,exact:true}).waitFor()
    return drawer
  }
  try {
    await page.goto(origin+'/#/patrol/alerts?deviceId='+fixture.device.id)
    await page.getByRole('heading',{name:'告警中心',exact:true}).waitFor()
    await row().getByText('模拟数据',{exact:false}).waitFor()
    let drawer=await detail()
    assert.equal(await drawer.getByRole('button',{name:'确认',exact:true}).count(),0)
    await drawer.getByRole('img',{name:/传感器历史曲线/}).waitFor()
    await page.keyboard.press('Escape')
    await drawer.waitFor({state:'hidden'})

    await page.getByRole('button',{name:'访问权限',exact:true}).click()
    const access=page.getByRole('dialog',{name:'设备访问权限'})
    await access.locator('#iot-token').fill(token)
    await access.getByRole('button',{name:'应用权限'}).click()
    await access.waitFor({state:'hidden'})
    await page.getByText('管理员权限',{exact:true}).waitFor()

    drawer=await detail()
    await drawer.getByLabel('处置备注').fill('浏览器开始核查')
    await drawer.getByRole('button',{name:'确认',exact:true}).click()
    await drawer.getByText('浏览器开始核查',{exact:true}).waitFor()
    await drawer.getByLabel('处置备注').fill('已复核')
    await drawer.getByRole('button',{name:'添加备注',exact:true}).click()
    await drawer.getByText('已复核',{exact:true}).waitFor()
    await drawer.getByRole('button',{name:'解决',exact:true}).click()
    await drawer.getByRole('button',{name:'关闭',exact:true}).click()
    await page.getByRole('button',{name:'确认关闭',exact:true}).click()
    await drawer.getByText('已关闭',{exact:true}).waitFor()
    assert(frames.some(frame=>frame.includes('"alertId":'+fixture.battery.id)),'STOMP alert notification missing')
    await page.keyboard.press('Escape')
    await drawer.waitFor({state:'hidden'})
    await chooseOption(page, page.getByRole('combobox',{name:'状态',exact:true}), '已关闭')
    await row().getByText('已关闭',{exact:true}).waitFor()

    await page.getByRole('button',{name:'规则管理',exact:true}).click()
    const rules=page.getByRole('dialog',{name:'告警规则'})
    await rules.getByRole('button',{name:'新增规则',exact:true}).click()
    const name=fixture.prefix+' 浏览器温度规则'
    await rules.getByLabel('规则名称',{exact:true}).fill(name)
    await chooseOption(page, rules.getByRole('combobox',{name:'指定设备',exact:true}), fixture.device.deviceName)
    await chooseOption(page, rules.getByRole('combobox',{name:'监测指标',exact:true}), /土壤温度/)
    await rules.getByLabel('触发阈值',{exact:true}).fill('21')
    await rules.getByLabel('恢复阈值（可选）',{exact:true}).fill('25')
    await rules.getByLabel('试算值（可选）',{exact:true}).fill('18')
    await rules.getByRole('button',{name:'运行试算',exact:true}).click()
    await rules.getByText('满足触发条件',{exact:false}).waitFor()
    await rules.getByRole('button',{name:'保存规则',exact:true}).click()
    await rules.locator('.alert-rule-row').filter({hasText:name}).getByRole('button',{name:'编辑',exact:true}).click()
    const updatedName=name+' 已编辑'
    await rules.getByLabel('规则名称',{exact:true}).fill(updatedName)
    await rules.getByRole('button',{name:'保存规则',exact:true}).click()
    const rule=rules.locator('.alert-rule-row').filter({hasText:updatedName})
    await rule.getByRole('button',{name:'停用',exact:true}).click()
    await page.getByRole('button',{name:'确认停用',exact:true}).click()
    await rule.getByText('已停用',{exact:false}).waitFor()

    const denied=await page.evaluate(()=>new Promise(resolve=>{
      const client=new WebSocket('ws://'+location.host+'/ws/iot','v12.stomp')
      const timer=setTimeout(()=>{client.close();resolve(false)},6000)
      client.onopen=()=>client.send('CONNECT\naccept-version:1.2\nAuthorization:Bearer qa-stage-a-operator\n\n\0')
      client.onmessage=event=>{
        if(event.data.startsWith('CONNECTED')) client.send('SUBSCRIBE\nid:all\ndestination:/topic/iot/alerts\n\n\0')
        if(event.data.startsWith('ERROR')) {clearTimeout(timer);client.close();resolve(true)}
      }
    }))
    assert(denied,'scoped operator unexpectedly subscribed to global alerts')
    for(const width of [768,390]) {
      await page.setViewportSize({width,height:850})
      assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow at '+width)
    }
    assert((await rules.getByRole('button',{name:'新增规则',exact:true}).boundingBox()).height>=44)
    assert.deepEqual(errors,[])
    console.log('Edge: alert drawer and curve, role gating, notes and state transitions, STOMP, rule create/edit/trial and mobile layouts passed.')
  } catch(error) {
    if(process.env.PEANUT_TEST_SCREENSHOT) await page.screenshot({path:process.env.PEANUT_TEST_SCREENSHOT,fullPage:true})
    throw error
  } finally {
    await browser.close()
  }
}
main().catch(error=>{console.error(error);process.exitCode=1})

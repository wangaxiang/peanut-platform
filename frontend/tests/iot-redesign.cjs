const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const path = require('node:path')
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core')

const origin = process.env.PEANUT_UI_URL
const live = origin === 'http://localhost:3000'
if (!live && origin !== 'http://127.0.0.1:13000') throw Error('Use localhost or the disposable Compose server')
const prefix = live ? 'peanut-platform' : 'peanut-device-qa'
const directory = process.env.PEANUT_UI_SCREENSHOTS
const validated = process.env.PEANUT_IOT_REDESIGN_BROWSER === 'true'
if (!validated) throw Error('Set PEANUT_IOT_REDESIGN_BROWSER=true for this write-enabled acceptance test')

function publish(guide) {
  const code = [
    'import json, sys',
    'from paho.mqtt import publish',
    'g = json.load(sys.stdin)',
    'publish.single(g["telemetryTopic"],json.dumps(g["example"]),qos=1,hostname="emqx",port=1884,',
    '    client_id=g["clientId"],auth={"username":g["username"],"password":g["secret"]})',
  ].join('\n')
  execFileSync('docker',['exec','-i',prefix+'-ai-service-1','python','-c',code],{input:JSON.stringify(guide),timeout:30000})
}
async function data(response) {
  assert.ok(response.ok(),String(response.status())+' '+(await response.text()).slice(0,400))
  return (await response.json()).data
}
async function main() {
  const browser=await chromium.launch({executablePath:process.env.PEANUT_TEST_CHROMIUM,
    args:['--enable-webgl','--use-angle=swiftshader','--enable-unsafe-swiftshader']})
  const page=await browser.newPage({viewport:{width:1440,height:1000},reducedMotion:'reduce'})
  const errors=[]
  page.on('pageerror',error=>errors.push(error.message))
  let hardware
  try {
    const fields=await data(await page.request.get(origin+'/api/fields?size=80'))
    const field=live?fields.content[0]:fields.content.find(row=>row.name==='物联网专项验收')
    assert.ok(field,'Acceptance field unavailable')
    const fieldId=field.id
    const capture=(name,extra={})=>directory&&page.screenshot({path:path.join(directory,'iot-redesign-'+name+'.png'),...extra})
    const goto=(route)=>page.goto(origin+'/#/patrol/'+route+(route.includes('?')?'&':'?')+'fieldId='+fieldId)

    await goto('overview')
    const navigation=page.getByRole('navigation',{name:'模块导航'})
    await page.getByRole('heading',{name:'监测驾驶舱',exact:true}).waitFor()
    assert.deepEqual(await navigation.locator('.forest-subnav a').allTextContents(),
      ['监测驾驶舱','设备接入与模拟','曲线与告警','无人机巡田'])
    assert.equal(await page.getByText('访问令牌',{exact:true}).count(),0)
    await page.getByRole('link',{name:'接入实机',exact:true}).waitFor()
    await page.locator('.ops-kpi-icon').first().waitFor()
    await page.locator('.iot-location-canvas canvas').waitFor()
    await capture('01-dashboard')

    await goto('devices')
    await page.getByRole('heading',{name:'设备接入与模拟',exact:true}).waitFor()
    await page.getByRole('button',{name:'更多管理',exact:true}).waitFor()
    await page.locator('.device-stat-grid').waitFor()
    await capture('02-devices')
    await page.getByRole('button',{name:'接入真实设备',exact:true}).click()
    const form=page.getByRole('dialog',{name:'接入真实设备'})
    const sn='UI-VERIFY-'+Date.now()
    await form.getByLabel('设备名称').fill('实机接入验收样例')
    await form.getByLabel('设备序列号 SN').fill(sn)
    const added=page.waitForResponse(r=>r.url().endsWith('/api/patrol/devices')&&r.request().method()==='POST')
    const credentials=page.waitForResponse(r=>r.url().endsWith('/connection')&&r.request().method()==='POST')
    await form.getByRole('button',{name:'登记并配置连接'}).click()
    hardware=await data(await added)
    const guide=await data(await credentials)
    assert.equal(guide.username,sn)
    const drawer=page.getByRole('dialog',{name:'实机 MQTT 接入向导'})
    await drawer.getByText('正在等待设备首包接入…',{exact:true}).waitFor()
    publish(guide)
    await drawer.getByText('实机已连通并上报最新读数',{exact:true}).waitFor({timeout:16000})
    await capture('05-hardware',{mask:[drawer.locator('.connection-facts > div').nth(3).locator('dd')],maskColor:'#2c5540'})
    await drawer.locator('.el-drawer__close-btn').click()
    await drawer.waitFor({state:'hidden'})
    await page.request.delete(origin+'/api/patrol/devices/'+hardware.id).then(data)
    hardware=null

    await page.getByRole('button',{name:'一键部署模拟套件',exact:true}).click()
    const kit=page.getByRole('dialog',{name:'一键部署地块演示套件'})
    const deploying=page.waitForResponse(r=>r.url().includes('/iot/simulator/kits/')&&r.request().method()==='POST')
    await kit.getByRole('button',{name:'部署并启动'}).click()
    const entries=await data(await deploying)
    assert.equal(entries.length,3)
    const simulator=page.getByRole('dialog',{name:'模拟演示沙盒'})
    await simulator.getByRole('button',{name:'正常波动'}).waitFor()
    await simulator.locator('canvas').first().waitFor({timeout:20000})
    assert.equal(await simulator.locator('.scene-card-grid button').count(),7)
    await capture('06-simulator')
    await simulator.locator('.el-drawer__close-btn').click()

    await goto('analytics')
    await page.getByRole('heading',{name:'曲线与告警',exact:true}).waitFor()
    await page.getByRole('button',{name:'1 小时',exact:true}).click()
    await page.locator('.analytics-workbench canvas').first().waitFor({timeout:20000})
    await capture('03-analytics')
    await page.getByRole('button',{name:'阈值告警中心',exact:true}).click()
    await page.getByRole('heading',{name:'告警中心',exact:true}).waitFor()
    await page.goto(origin+'/#/patrol/alerts?fieldId='+fieldId)
    await page.waitForURL('**/#/patrol/analytics?*')
    await page.getByRole('heading',{name:'告警中心',exact:true}).waitFor()

    await goto('missions')
    await page.getByRole('button',{name:'新建巡田任务'}).click()
    await page.getByLabel('任务名称').fill(live?'演示航线 · 本机验收':'演示航线 · 浏览器验收')
    await page.locator('.mission-map canvas').waitFor()
    const waypoints=page.locator('.mission-map-toolbar span')
    assert.ok(Number((await waypoints.innerText()).match(/\d+/)[0])>=4)
    await page.getByText('选择在线无人机',{exact:true}).click()
    await page.getByRole('option',{name:/巡田无人机.*模拟/}).first().click()
    const inserted=page.waitForResponse(r=>r.url().endsWith('/api/patrol/tasks')&&r.request().method()==='POST')
    await page.getByRole('button',{name:'保存并起飞'}).click()
    const task=await data(await inserted)
    assert.ok(task.routeGeojson.features.length>=4)
    await page.getByRole('button',{name:'隐藏 NDVI',exact:true}).waitFor({timeout:45000})
    await page.locator('.ndvi-ring').waitFor()
    await page.waitForTimeout(900)
    await capture('04-missions')
    assert.deepEqual(errors,[])
    console.log('Four workbenches, hardware first packet, simulator sandbox and generated patrol route plus NDVI passed.')
  } finally {
    if(hardware) await page.request.delete(origin+'/api/patrol/devices/'+hardware.id).catch(()=>{})
    await browser.close()
  }
}
main().catch(error=>{console.error(error);process.exitCode=1})

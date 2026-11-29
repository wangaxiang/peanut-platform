const assert=require('node:assert/strict')
const {execFileSync}=require('node:child_process')
const {chromium}=require(process.env.PLAYWRIGHT_MODULE||'playwright-core')

const {PEANUT_PATROL_TEST_URL:origin,PEANUT_PATROL_TEST_TOKEN:token,PEANUT_PATROL_TEST_AI_CONTAINER:container}=process.env
if(process.env.PEANUT_DISPOSABLE_PATROL_TEST!=='true'||!origin||!token||!container?.startsWith('peanut-device-qa-')) {
  throw new Error('Specify the isolated patrol test environment')
}
const fixture=JSON.parse(execFileSync('docker',['exec',container,'cat','/tmp/iot-stage-d-fixture.json'],{encoding:'utf8'}))

async function main() {
  const browser=await chromium.launch({executablePath:process.env.PEANUT_TEST_CHROMIUM,
    args:['--enable-webgl','--use-angle=swiftshader','--enable-unsafe-swiftshader']})
  const page=await browser.newPage({viewport:{width:1440,height:950},timezoneId:'Asia/Shanghai',reducedMotion:'reduce'})
  const errors=[]
  page.on('pageerror',error=>errors.push(error.message))
  const workName='浏览器维护 '+fixture.fieldId+' '+Date.now()
  async function detailTab(name) {await page.getByRole('tab',{name,exact:true}).click()}
  async function selectField() {
    const field=page.getByRole('combobox',{name:'总览地块',exact:true})
    await page.locator('.el-select').filter({has:field}).click()
    await field.fill(fixture.fieldName)
    const filtered=page.waitForResponse(r=>r.ok()&&r.url().includes('/api/iot/overview')&&r.url().includes('fieldId='+fixture.fieldId))
    await page.getByRole('option',{name:fixture.fieldName,exact:true}).click()
    assert.equal((await (await filtered).json()).data.total,2)
  }
  try {
    await page.goto(origin+'/#/patrol/overview')
    await page.getByRole('heading',{name:'农业物联网监测中心'}).waitFor()
    await page.getByRole('button',{name:'访问权限',exact:true}).click()
    const access=page.getByRole('dialog',{name:'设备访问权限'})
    await access.locator('#iot-token').fill(token)
    await access.getByRole('button',{name:'应用权限'}).click()
    await access.waitFor({state:'hidden'})
    await selectField()
    const card=page.getByRole('link',{name:/在线设备/}).first()
    assert((await card.getAttribute('href')).includes('fieldId='+fixture.fieldId))
    assert((await card.getAttribute('href')).includes('online=true'))
    const directory=page.waitForResponse(r=>r.ok()&&new URL(r.url()).pathname==='/api/patrol/devices'
      &&r.url().includes('fieldId='+fixture.fieldId)&&r.url().includes('online=true'))
    await card.click()
    const filteredRows=(await (await directory).json()).data.content
    assert(filteredRows.length>0&&filteredRows.every(row=>row.online&&row.fieldId===fixture.fieldId))
    await page.getByRole('link',{name:'监测总览',exact:true}).click()
    await selectField()
    const point=page.locator('.iot-map-marker[data-device-id="'+fixture.simulated.id+'"]')
    assert.equal(await point.getAttribute('data-source'),'field')
    await point.click()
    let drawer=page.getByRole('dialog',{name:'地图设备摘要'})
    await drawer.getByText('地块参考位置',{exact:false}).waitFor()
    await page.keyboard.press('Escape')
    await drawer.waitFor({state:'hidden'})
    const listing=page.getByRole('list',{name:'地图设备列表'}).getByRole('button',{name:new RegExp(fixture.simulated.deviceName)})
    await listing.click()
    drawer=page.getByRole('dialog',{name:'地图设备摘要'})
    await drawer.getByRole('link',{name:'打开设备详情'}).click()
    await page.getByRole('heading',{name:fixture.simulated.deviceName,exact:true}).waitFor()
    await detailTab('实时指标')
    await page.getByText('土壤温度',{exact:true}).waitFor()
    await detailTab('历史曲线')
    await page.getByRole('img',{name:/传感器历史曲线/}).waitFor({timeout:20000})
    await detailTab('原始遥测')
    await page.locator('.ops-list details summary').first().click()
    await page.locator('.ops-list pre').first().waitFor()
    assert.match(await page.locator('.ops-list pre').first().textContent(),/soil_temp_c/)
    await detailTab('维护工单')
    await page.getByRole('button',{name:'新增维护记录',exact:true}).click()
    let form=page.getByRole('dialog',{name:'新增维护记录'})
    await form.locator('#maint-description').fill(workName)
    await form.getByLabel('优先级',{exact:true}).selectOption('high')
    await form.getByLabel('负责人',{exact:true}).fill('验收负责人')
    await form.getByRole('button',{name:'保存维护记录'}).click()
    await form.waitFor({state:'hidden'})
    const work=page.locator('.device-maintenance li').filter({hasText:workName})
    await work.getByText('计划中',{exact:false}).waitFor()
    for(const status of ['进行中','已完成']) {
      await work.getByRole('button',{name:'编辑工单'}).click()
      form=page.getByRole('dialog',{name:'编辑维护工单'})
      await form.locator('.el-select').nth(1).click()
      await page.getByRole('option',{name:status,exact:true}).click()
      if(status==='已完成') await form.getByLabel('处理结果',{exact:true}).fill('巡检完成并记录')
      await form.getByRole('button',{name:'保存维护记录'}).click()
      await form.waitFor({state:'hidden'})
      await work.getByText(status,{exact:false}).waitFor()
    }
    await work.getByText('巡检完成并记录',{exact:false}).waitFor()
    await detailTab('事件与审计')
    await page.getByText('更新维护工单',{exact:true}).first().waitFor()
    await detailTab('连接配置')
    await page.getByRole('link',{name:'打开模拟设备实验室'}).waitFor()
    for(const width of [768,390]) {
      await page.setViewportSize({width,height:844})
      assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'overflow at '+width)
    }
    await page.goto(origin+'/#/patrol/devices/'+fixture.simulated.id+'?tab=maintenance')
    const add=page.getByRole('button',{name:'新增维护记录',exact:true})
    await add.waitFor()
    assert((await add.boundingBox()).height>=44)
    await page.goto(origin+'/#/patrol/overview')
    await page.getByRole('heading',{name:'农业物联网监测中心'}).waitFor()
    assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'mobile overview overflow')
    await selectField()
    const drill=page.getByRole('link',{name:fixture.alert.title,exact:true})
    await drill.click()
    await page.getByRole('dialog',{name:'告警详情'}).getByRole('heading',{name:fixture.alert.title,exact:true}).waitFor()
    assert.deepEqual(errors,[])
    console.log('Edge: overview filters/KPI, map and directory links, device tabs, charts and raw data, maintenance, events and responsive UI passed.')
  } catch(error) {
    if(process.env.PEANUT_TEST_SCREENSHOT) await page.screenshot({path:process.env.PEANUT_TEST_SCREENSHOT,fullPage:true})
    throw error
  } finally {await browser.close()}
}
main().catch(error=>{console.error(error);process.exitCode=1})

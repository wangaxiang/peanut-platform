const assert = require('node:assert/strict')
const chooseOption = require('./element-select.cjs')
const { execFileSync } = require('node:child_process')
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright-core')

const origin = process.env.PEANUT_PATROL_TEST_URL
const container = process.env.PEANUT_PATROL_TEST_AI_CONTAINER
if (process.env.PEANUT_DISPOSABLE_PATROL_TEST !== 'true' || !origin || !container?.startsWith('peanut-device-qa-')) {
  throw new Error('Specify the isolated patrol test environment and its AI container')
}
const fixture = JSON.parse(execFileSync('docker', ['exec', container, 'cat', '/tmp/iot-stage-b-fixture.json'], { encoding:'utf8' }))

async function main() {
  const browser = await chromium.launch({ executablePath:process.env.PEANUT_TEST_CHROMIUM })
  const page = await browser.newPage({ viewport:{width:1440,height:950},timezoneId:'Asia/Shanghai',acceptDownloads:true })
  const errors=[]
  const frames=[]
  page.on('pageerror', error=>errors.push(error.message))
  page.on('websocket', socket=>socket.on('framereceived',event=>frames.push(String(event.payload))))
  try {
    await page.goto(origin+'/#/sensors')
    await page.getByRole('heading',{name:'传感器监测',exact:true}).waitFor()
    await chooseOption(page, page.getByRole('combobox',{name:'数据来源'}), '模拟数据')
    const selector=page.getByRole('combobox',{name:'选择设备',exact:true})
    await page.locator('.el-select').filter({has:selector}).click()
    await selector.fill(fixture.simulator.deviceName)
    const option=page.getByRole('option',{name:fixture.simulator.deviceName+' · 模拟数据',exact:true})
    await option.waitFor()
    if(await option.getAttribute('aria-selected')!=='true') await option.click()
    await page.getByRole('heading',{name:'历史遥测'}).click()
    const metrics=page.getByRole('combobox',{name:'选择指标',exact:true})
    await page.locator('.el-select').filter({has:metrics}).click()
    const air=page.getByRole('option',{name:'空气温度',exact:true})
    await air.waitFor()
    if(await air.getAttribute('aria-selected')!=='true') await air.click()
    await page.getByRole('heading',{name:'历史遥测'}).click()
    await chooseOption(page, page.getByRole('combobox',{name:'时间范围'}), '1 小时')
    const canvas=page.getByRole('img',{name:/传感器历史曲线/}).first()
    await canvas.waitFor({timeout:25000})
    await canvas.evaluate(async node=>{
      const resource=performance.getEntriesByType('resource').find(item=>/\/assets\/chart-/.test(item.name))
      const exports=await import(resource.name)
      const chartClass=Object.values(exports).find(value=>typeof value?.getChart==='function')
      const chart=chartClass.getChart(node)
      if(!chart.data.datasets.some(dataset=>dataset.threshold)) throw new Error('missing reference lines')
      const point=chart.getDatasetMeta(0).data.find(item=>!item.skip&&item.x>=chart.chartArea.left&&item.x<=chart.chartArea.right)
      if(!point) throw new Error('no visible points')
      const rect=node.getBoundingClientRect()
      node.dispatchEvent(new MouseEvent('mousemove',{clientX:rect.left+point.x,clientY:rect.top+point.y,bubbles:true}))
      await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))
      if(!chart.tooltip.getActiveElements().length) throw new Error('tooltip did not display')
    })
    await page.getByText('实时连接',{exact:true}).waitFor()
    for (let i=0;i<20&&!frames.some(frame=>frame.includes('"deviceId":'+fixture.simulator.id));i++) {
      await new Promise(resolve=>setTimeout(resolve,500))
    }
    assert(frames.some(frame=>frame.includes('"deviceId":'+fixture.simulator.id)),'STOMP delivered simulator telemetry')
    await page.getByRole('button',{name:'放大',exact:true}).first().click()
    assert(await page.getByRole('button',{name:'重置视图',exact:true}).first().isEnabled())
    await page.getByRole('button',{name:'向后平移',exact:true}).first().click()
    await page.getByRole('button',{name:'重置视图',exact:true}).first().click()
    await page.getByRole('button',{name:'数据表',exact:true}).click()
    await page.getByRole('table').first().waitFor()
    await page.getByRole('cell',{name:'模拟数据',exact:true}).first().waitFor()
    const download=page.waitForEvent('download')
    await page.getByRole('button',{name:'导出 CSV'}).click()
    assert.equal((await download).suggestedFilename(),'telemetry.csv')

    await page.reload()
    await page.getByRole('heading',{name:'传感器监测',exact:true}).waitFor()
    await page.getByRole('img',{name:/传感器历史曲线/}).first().waitFor()
    for (const width of [768,390]) {
      await page.setViewportSize({width,height:844})
      assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'page overflow at '+width)
    }
    const mobileTable=page.getByRole('button',{name:'数据表',exact:true})
    assert((await mobileTable.boundingBox()).height>=44)
    await mobileTable.click()
    await page.getByRole('cell',{name:'模拟数据',exact:true}).first().waitFor()
    assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'mobile table overflow')
    const blocked=await page.evaluate(({field,token})=>new Promise((resolve,reject)=>{
      const socket=new WebSocket('ws://'+location.host+'/ws/iot','v12.stomp')
      const timeout=setTimeout(()=>{socket.close();reject(new Error('STOMP denial timed out'))},8000)
      socket.onopen=()=>socket.send('CONNECT\naccept-version:1.2\nheart-beat:0,0\nAuthorization:Bearer '+token+'\n\n\0')
      socket.onmessage=event=>{
        if(event.data.startsWith('CONNECTED')) socket.send('SUBSCRIBE\nid:denied\ndestination:/topic/iot/field/'+field+'/telemetry\n\n\0')
        if(event.data.startsWith('ERROR')) {clearTimeout(timeout);socket.close();resolve(true)}
      }
    }),{field:fixture.field,token:'qa-stage-a-operator'})
    assert(blocked)
    assert.deepEqual(errors,[])
    console.log('Edge: STOMP telemetry and denied cross-field subscriptions, history, zoom, table, CSV and responsive layouts passed.')
  } catch (error) {
    if(process.env.PEANUT_TEST_SCREENSHOT) await page.screenshot({path:process.env.PEANUT_TEST_SCREENSHOT,fullPage:true})
    throw error
  } finally {
    await browser.close()
  }
}
main().catch(error=>{console.error(error);process.exitCode=1})

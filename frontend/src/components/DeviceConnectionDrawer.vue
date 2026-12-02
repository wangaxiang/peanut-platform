<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { CircleCheck, Connection, CopyDocument, Hide, View } from '@element-plus/icons-vue'
import { ElDrawer, ElMessage } from 'element-plus'
import { getDeviceConnection, getDeviceDetail, getMetricDefinitions } from '../api/iot'
import { requestMessage } from '../api/patrol'
import { useStompClient } from '../composables/useStompClient'

const props=defineProps({device:Object})
const emit=defineEmits(['close'])
const guide=ref(null), error=ref(''), connected=ref(false), loading=ref(false), latest=ref(null)
const revealed=ref(false), definitions=ref({})
let socket,timer,request=0,startedAt
const json=computed(()=>guide.value?JSON.stringify(guide.value.example,null,2):'')
const sh=value=>"'"+String(value).replaceAll("'","'\\''")+"'"
const command=computed(()=>{
  const g=guide.value
  if(!g) return ''
  const payload=JSON.stringify(g.example)
  return ['mosquitto_pub','-h',sh(g.host),'-p',g.port,'-i',sh(g.clientId),'-u',sh(g.username),'-P',
    sh(g.secret),'-q','1','-t',sh(g.telemetryTopic),'-m',sh(payload)].join(' ')
})
const python=computed(()=>{
  const g=guide.value
  if(!g) return ''
  return [
    'import json, uuid',
    'from paho.mqtt import publish',
    'payload = json.loads('+JSON.stringify(JSON.stringify(g.example))+')',
    'payload["messageId"] = str(uuid.uuid4())',
    'publish.single('+JSON.stringify(g.telemetryTopic)+', json.dumps(payload), qos=1,',
    '    hostname='+JSON.stringify(g.host)+', port='+g.port+', client_id='+JSON.stringify(g.clientId)+',',
    '    auth={"username": '+JSON.stringify(g.username)+', "password": '+JSON.stringify(g.secret)+'})',
  ].join('\n')
})
function stop() {
  request++
  socket?.deactivate()
  socket=undefined
  clearInterval(timer)
}
function evaluate(row) {
  if(!row?.lastTelemetryAt || Date.parse(row.lastTelemetryAt)<=startedAt) return
  connected.value=true
  latest.value=row.metrics??row.latestMetrics
}
async function refresh(id,current) {
  try {
    const data=await getDeviceDetail(id)
    if(current===request) evaluate(data.device)
  } catch { /* A missed poll is retried while the guide is open. */ }
}
async function load() {
  const id=props.device?.id
  stop()
  const current=request
  revealed.value=false
  guide.value=null; error.value='';connected.value=false;latest.value=null
  if(!id) return
  loading.value=true
  try {
    const [previous,metrics]=await Promise.all([getDeviceDetail(id),getMetricDefinitions()])
    const result=await getDeviceConnection(id)
    if(current!==request) return
    definitions.value=Object.fromEntries(metrics.map(item=>[item.code,item.displayName]))
    startedAt=Date.parse(previous.device.lastTelemetryAt)||0
    guide.value=result
    socket=useStompClient(['/topic/iot/device/'+id+'/status'],frame=>evaluate(JSON.parse(frame.body)))
    socket.activate()
    timer=setInterval(()=>refresh(id,current),2500)
  } catch(cause) { if(current===request) error.value=requestMessage(cause,'生成接入配置失败') }
  finally { if(current===request) loading.value=false }
}
async function copy(value) {
  try { await navigator.clipboard.writeText(value);ElMessage.success('已复制') }
  catch { ElMessage.error('浏览器无法自动复制，请选中文字后复制') }
}
watch(()=>props.device?.id,load,{immediate:true})
onBeforeUnmount(stop)
</script>

<template>
  <ElDrawer :model-value="!!device" title="实机 MQTT 接入向导" size="min(100vw,600px)"
    @update:model-value="open=>{if(!open)emit('close')}">
    <section class="connection-guide">
      <p v-if="loading" role="status">正在生成设备专属凭证…</p>
      <p v-if="error" class="monitor-error" role="alert">{{ error }}</p>
      <template v-if="guide">
        <div class="connection-hero"><Connection /><div><h2>{{ device.deviceName }}</h2><p>02 配置 MQTT · {{ guide.username }}</p></div></div>
        <div class="connection-status" :class="{ 'is-connected':connected }" aria-live="polite">
          <CircleCheck v-if="connected" /><span v-else class="connection-pulse"></span>
          {{ connected?'实机已连通并上报最新读数':'正在等待设备首包接入…' }}
        </div>
        <ul v-if="connected&&latest" class="latest-packet">
          <li v-for="(reading,code) in latest" :key="code"><span>{{ definitions[code] ?? code }}</span><strong>{{ reading.value }} <small>{{ reading.unit }}</small></strong></li>
        </ul>
        <p class="monitor-muted">密钥仅在本次展示。若设备不在本机，请使用服务器可达的地址及开放的设备端口。</p>
        <dl class="connection-facts">
          <div v-for="item in [['Broker',guide.host+':'+guide.port],['ClientId',guide.clientId],['Username',guide.username],
            ['设备密钥',guide.secret],['遥测 Topic',guide.telemetryTopic],['状态 Topic',guide.statusTopic]]" :key="item[0]">
            <dt>{{ item[0] }}</dt><dd><code>{{ item[0]==='设备密钥'&&!revealed?'••••••••••••':item[1] }}</code><el-button v-if="item[0]==='设备密钥'" link :aria-label="revealed?'隐藏设备密钥':'显示设备密钥'" @click="revealed=!revealed"><component :is="revealed?Hide:View" /></el-button><el-button link :aria-label="'复制 '+item[0]" @click="copy(item[1])"><CopyDocument /></el-button></dd>
          </div>
        </dl>
        <details v-for="item in [['标准 JSON 报文',json],['mosquitto_pub 命令',command],['Python paho-mqtt 脚本',python]]" :key="item[0]" class="iot-disclosure">
          <summary>{{ item[0] }}</summary>
          <el-button size="small" @click="copy(item[1])">复制</el-button><pre>{{ item[1] }}</pre>
        </details>
      </template>
    </section>
  </ElDrawer>
</template>

<script setup>
import { nextTick, ref, watch } from 'vue'
import qrcode from 'qrcode-generator'

const props=defineProps({device:{type:Object,required:true}})
const open=defineModel({type:Boolean,default:false})
const canvas=ref()
const error=ref('')
const url=()=>new URL('/#/patrol/devices?deviceId='+props.device.id,location.origin).href

function draw() {
  if (!canvas.value) return
  const row=props.device
  const ctx=canvas.value.getContext('2d')
  const qr=qrcode(0,'M')
  qr.addData(url())
  qr.make()
  ctx.fillStyle='#ffffff'
  ctx.fillRect(0,0,760,360)
  ctx.fillStyle='#103e2c'
  ctx.fillRect(0,0,760,112)
  ctx.fillStyle='#e7f3eb'
  ctx.font='21px sans-serif'
  ctx.fillText('花生精准服务 · 田间设备铭牌',32,40)
  ctx.fillStyle='#ffffff'
  ctx.font='bold 30px sans-serif'
  ctx.fillText(row.deviceName,32,84,686)
  const locationText=row.installLocation ?? (row.longitude!=null&&row.latitude!=null
    ? row.longitude+', '+row.latitude : '未登记')
  for (const [index,[label,value]] of [['序列号 SN',row.deviceSn],['所属地块',row.fieldName ?? '未绑定'],['安装位置',locationText]].entries()) {
    const y=144+index*65
    ctx.fillStyle='#506960'
    ctx.font='18px sans-serif'
    ctx.fillText(label,32,y)
    ctx.fillStyle='#102b20'
    ctx.font='bold 22px sans-serif'
    ctx.fillText(value,32,y+29,462)
  }
  const modules=qr.getModuleCount()
  const size=Math.floor(208/(modules+8))
  const start=532+Math.floor((208-modules*size)/2)
  const top=122+Math.floor((208-modules*size)/2)
  ctx.fillStyle='#0b2117'
  for (let y=0;y<modules;y++) {
    for(let x=0;x<modules;x++) if(qr.isDark(y,x)) ctx.fillRect(start+x*size,top+y*size,size,size)
  }
  ctx.font='18px sans-serif'
  ctx.fillText('扫码打开设备详情',560,335)
}
function render() {
  error.value=''
  try { draw() } catch { error.value='暂时无法生成铭牌' }
}
watch(open,async value=>{if(value){await nextTick();render()}})
function download() {
  const link=document.createElement('a')
  link.href=canvas.value.toDataURL('image/png')
  link.download=props.device.deviceSn+'-田间设备铭牌.png'
  link.click()
}
</script>

<template>
  <el-dialog v-model="open" title="田间设备铭牌" width="min(660px,94vw)" append-to-body @opened="render">
    <p v-if="error" role="alert">{{ error }}</p>
    <canvas ref="canvas" class="device-nameplate" width="760" height="360" role="img"
      :aria-label="device.deviceName+'的田间设备铭牌'" />
    <template #footer>
      <el-button type="primary" :disabled="!!error" @click="download">下载 PNG</el-button>
    </template>
  </el-dialog>
</template>

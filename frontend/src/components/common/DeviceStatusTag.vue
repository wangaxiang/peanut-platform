<script setup>
import { CircleCheck, CircleClose } from '@element-plus/icons-vue'
defineProps({ online: Boolean })
</script>
<template><span class="bp-status-tag" :class="{ online }"><component :is="online ? CircleCheck : CircleClose" aria-hidden="true" />{{ online ? '在线' : '离线' }}</span></template>

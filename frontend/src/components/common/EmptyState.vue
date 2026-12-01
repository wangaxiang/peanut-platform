<script setup>
defineProps({ message: { type: String, default: '暂无数据' } })
</script>
<template><p class="bp-status" role="status">{{ message }}</p></template>

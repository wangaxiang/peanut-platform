<script setup>
defineProps({ message: String })
defineEmits(['retry'])
</script>
<template><div class="bp-status" role="alert"><p>{{ message }}</p><button type="button" class="bp-control" @click="$emit('retry')">重试</button></div></template>

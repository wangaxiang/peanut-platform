<script setup>
defineProps({ label: String, value: [String, Number] })
</script>
<template><div class="bp-stat-card"><span>{{ label }}</span><strong>{{ value }}</strong><slot /></div></template>

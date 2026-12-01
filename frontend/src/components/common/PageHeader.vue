<script setup>
defineProps({ title: { type: String, required: true } })
</script>
<template><header class="bp-page-header"><h1>{{ title }}</h1><slot /></header></template>

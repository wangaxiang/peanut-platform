<script setup>
defineProps({fieldId:Number})
</script>

<template>
  <a v-if="fieldId" class="field-map-link" :href="'#/fields?fieldId='+fieldId">在地图查看此地块</a>
</template>

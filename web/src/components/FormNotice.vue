<script setup lang="ts">
import { ref, watch } from 'vue'

const props = defineProps<{ message?: string; id?: string }>()
const visibleMessage = ref(props.message ?? '')

// Keep the outgoing text in place while the row collapses.
watch(() => props.message, (message) => {
  if (message) visibleMessage.value = message
})
</script>

<template>
  <div class="notice-row" :class="{ 'notice-row-open': message }" :aria-hidden="!message">
    <div class="notice-clip">
      <div :id="id" role="alert"><slot :message="visibleMessage">{{ visibleMessage }}</slot></div>
    </div>
  </div>
</template>

<style scoped>
.notice-row {
  display: grid;
  grid-template-rows: 0fr;
  opacity: 0;
  transition: grid-template-rows 190ms cubic-bezier(0.22, 1, 0.36, 1), opacity 135ms ease;
}

.notice-row-open {
  grid-template-rows: 1fr;
  opacity: 1;
}

.notice-clip {
  min-height: 0;
  overflow: hidden;
}
</style>

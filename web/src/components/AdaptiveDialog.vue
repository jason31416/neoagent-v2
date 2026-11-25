<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref } from 'vue'

defineOptions({ inheritAttrs: false })

const props = defineProps<{
  labelledby: string
  wide?: boolean
  dismissOnBackdrop?: boolean
  dismissDisabled?: boolean
}>()
const emit = defineEmits<{ closed: [] }>()
const dialog = ref<HTMLDialogElement>()
const closing = ref(false)
let sizeAnimation: Animation | undefined
let resizeVersion = 0

function show(): boolean {
  const modal = dialog.value
  if (!modal || modal.open) return false
  modal.showModal()
  const body = modal.querySelector<HTMLElement>('.adaptive-dialog-scroll')
  if (body) body.scrollTop = 0
  return true
}

async function resize(change: () => void) {
  const modal = dialog.value
  if (!modal?.open || closing.value) return
  const version = ++resizeVersion
  const before = modal.offsetHeight
  change()
  await nextTick()
  if (!modal?.open || closing.value || version !== resizeVersion) return

  sizeAnimation?.cancel()
  const after = modal.offsetHeight
  if (!before || Math.abs(before - after) <= 1 || window.matchMedia('(prefers-reduced-motion: reduce)').matches) return

  // Animate the shell so its scroll area and footer stay in the same layout flow.
  sizeAnimation = modal.animate([{ height: `${before}px` }, { height: `${after}px` }], {
    duration: 225,
    easing: 'cubic-bezier(0.22, 1, 0.36, 1)',
  })
}

async function close() {
  const modal = dialog.value
  if (!modal?.open || closing.value) return

  // Preserve the current geometry when closing interrupts another animation.
  const style = getComputedStyle(modal)
  modal.style.setProperty('--exit-opacity', style.opacity)
  modal.style.setProperty('--exit-transform', style.transform)
  modal.style.setProperty('--exit-shade-opacity', getComputedStyle(modal, '::backdrop').opacity)
  modal.style.height = `${modal.offsetHeight}px`
  sizeAnimation?.cancel()
  resizeVersion++
  closing.value = true
  await nextTick()
  await Promise.allSettled(modal.getAnimations().map((animation) => animation.finished))
  modal.close()
  for (const property of ['height', '--exit-opacity', '--exit-transform', '--exit-shade-opacity']) {
    modal.style.removeProperty(property)
  }
  closing.value = false
  if (dialog.value === modal) emit('closed')
}

function dismiss() {
  if (!props.dismissDisabled) void close()
}

onBeforeUnmount(() => {
  resizeVersion++
  sizeAnimation?.cancel()
})

defineExpose({ show, close, resize })
</script>

<template>
  <Teleport to="body">
    <dialog
      ref="dialog"
      v-bind="$attrs"
      :aria-labelledby="labelledby"
      :aria-busy="dismissDisabled"
      :inert="closing"
      class="adaptive-dialog"
      :class="{ 'adaptive-dialog-wide': wide, 'adaptive-dialog-closing': closing }"
      @cancel.prevent="dismiss"
      @click.self="dismissOnBackdrop && dismiss()"
    >
      <slot name="header" />
      <div class="adaptive-dialog-scroll scroll-thin">
        <slot />
      </div>
      <slot name="footer" />
    </dialog>
  </Teleport>
</template>

<style scoped>
.adaptive-dialog {
  --dialog-top: clamp(0.75rem, 10dvh, 6rem);
  --adaptive-dialog-max-height: calc(100dvh - var(--dialog-top) - 0.75rem);
  position: fixed;
  inset: 0;
  margin: var(--dialog-top) auto auto;
  width: min(calc(100% - 1.5rem), 28rem);
  height: var(--adaptive-dialog-height, fit-content);
  max-height: var(--adaptive-dialog-max-height);
  overflow: hidden;
  border: 1px solid var(--color-slate-200);
  border-radius: 0.75rem;
  background: white;
  color: var(--color-slate-900);
  box-shadow: var(--shadow-2xl);
  padding: 0;
}

.adaptive-dialog-wide {
  width: min(calc(100% - 1.5rem), 35rem);
}

.adaptive-dialog[open] {
  display: flex;
  flex-direction: column;
  animation: dialog-in 200ms cubic-bezier(0.22, 1, 0.36, 1) both;
}

.adaptive-dialog::backdrop {
  background: rgb(15 23 42 / 30%);
  animation: shade-in 160ms ease-out both;
}

.adaptive-dialog[open].adaptive-dialog-closing {
  animation: dialog-out 120ms ease-in both;
}

.adaptive-dialog-closing::backdrop {
  animation: shade-out 120ms ease-in both;
}

.adaptive-dialog-scroll {
  flex: 1 1 auto;
  min-height: 0;
  overflow: hidden auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
}

@media (max-height: 460px), (max-width: 38rem) {
  .adaptive-dialog { --dialog-top: 0.75rem; }
}

@keyframes dialog-in {
  0% { opacity: 0; transform: translateY(-6px); }
  72% { opacity: 1; transform: translateY(1px); }
  100% { opacity: 1; transform: translateY(0); }
}

@keyframes dialog-out {
  from { opacity: var(--exit-opacity, 1); transform: var(--exit-transform, none); }
  to { opacity: 0; transform: var(--exit-transform, none); }
}

@keyframes shade-in {
  from { opacity: 0; }
  to { opacity: 1; }
}

@keyframes shade-out {
  from { opacity: var(--exit-shade-opacity, 1); }
  to { opacity: 0; }
}

@media (prefers-reduced-motion: reduce) {
  .adaptive-dialog[open], .adaptive-dialog[open].adaptive-dialog-closing,
  .adaptive-dialog::backdrop { animation: none; }
}
</style>

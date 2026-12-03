import { ref } from 'vue'

/**
 * 列表项的按下形变：按在中心时只是轻微缩放，越靠近一侧，
 * 那一侧就往里退得越多。左右连续变化，没有二选一的切换点。
 */
export function usePressTilt() {
  const pressedId = ref<string | null>(null)
  const pressedT = ref(0)
  let clearTimer: number | undefined

  function start(id: string, event: PointerEvent) {
    if (event.button !== 0) return
    const target = event.currentTarget as HTMLElement | null
    if (!target) return
    if (clearTimer !== undefined) {
      window.clearTimeout(clearTimer)
      clearTimer = undefined
    }
    const rect = target.getBoundingClientRect()
    const ratio = rect.width > 0 ? (event.clientX - rect.left) / rect.width : 0.5
    pressedId.value = id
    pressedT.value = Math.max(-1, Math.min(1, ratio * 2 - 1))
  }

  function end() {
    if (clearTimer !== undefined) window.clearTimeout(clearTimer)
    // 支点保留到回弹结束，避免松手瞬间跳回中间。
    clearTimer = window.setTimeout(() => {
      clearTimer = undefined
      pressedId.value = null
      pressedT.value = 0
    }, 160)
  }

  function styleFor(id: string): Record<string, string> | undefined {
    if (pressedId.value !== id) return undefined
    const t = pressedT.value
    return {
      '--press-tilt': `${(t * 2.8).toFixed(2)}deg`,
      '--press-origin': `${(50 - t * 38).toFixed(2)}% center`,
    }
  }

  function dispose() {
    if (clearTimer !== undefined) window.clearTimeout(clearTimer)
  }

  return { start, end, styleFor, dispose }
}

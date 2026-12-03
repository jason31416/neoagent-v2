<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { ChevronRight, Plus, Search, Server, X } from 'lucide-vue-next'
import AdaptiveDialog from '@/components/AdaptiveDialog.vue'
import deepseekIcon from '@/assets/providers/deepseek.svg'
import openaiIcon from '@/assets/providers/openai.svg'
import openrouterIcon from '@/assets/providers/openrouter.svg'
import opencodeIcon from '@/assets/providers/opencode.svg'

export interface ProviderPreset {
  id: string
  name: string
  type: string
  baseUrl: string
  icon?: string
}

const emit = defineEmits<{ close: []; select: [preset: ProviderPreset | null] }>()
const presets: ProviderPreset[] = [
  {
    id: 'deepseek',
    name: 'DeepSeek',
    type: 'deepseek',
    baseUrl: 'https://api.deepseek.com',
    icon: deepseekIcon,
  },
  {
    id: 'openai',
    name: 'OpenAI',
    type: 'openai-compatible',
    baseUrl: 'https://api.openai.com/v1',
    icon: openaiIcon,
  },
  {
    id: 'openrouter',
    name: 'OpenRouter',
    type: 'openai-compatible',
    baseUrl: 'https://openrouter.ai/api/v1',
    icon: openrouterIcon,
  },
  {
    id: 'opencode',
    name: 'OpenCode',
    type: 'openai-compatible',
    baseUrl: 'https://opencode.ai/inference/openai/v1',
    icon: opencodeIcon,
  },
  {
    id: 'opencode-go',
    name: 'OpenCode Go',
    type: 'openai-compatible',
    baseUrl: 'https://opencode.ai/inference/go/openai/v1',
    icon: opencodeIcon,
  },
  {
    id: 'commandcode',
    name: 'Command Code',
    type: 'openai-compatible',
    baseUrl: 'https://api.commandcode.ai/provider/v1',
  },
  {
    id: 'mimo-code',
    name: 'MiMo Code',
    type: 'openai-compatible',
    baseUrl: 'https://token-plan-cn.xiaomimimo.com/v1',
  },
]
const dialog = ref<InstanceType<typeof AdaptiveDialog>>()
const query = ref('')
const searchEl = ref<HTMLInputElement>()
const filtered = computed(() => {
  const value = query.value.trim().toLowerCase()
  return presets.filter((preset) =>
    `${preset.name} ${preset.baseUrl}`.toLowerCase().includes(value),
  )
})

async function open(keepQuery = false) {
  if (!keepQuery) query.value = ''
  await nextTick()
  if (!dialog.value?.show()) return false
  if (window.matchMedia('(hover: hover) and (pointer: fine)').matches) {
    searchEl.value?.focus({ preventScroll: true })
  }
  return true
}

async function close() {
  await dialog.value?.close()
}

defineExpose({ open, close })
</script>

<template>
  <AdaptiveDialog
    ref="dialog"
    labelledby="provider-picker-title"
    style="--adaptive-dialog-height: 30rem"
    dismiss-on-backdrop
    @closed="emit('close')"
  >
    <template #header>
      <header class="shrink-0 border-b border-slate-100 px-4 sm:px-5">
        <div class="flex min-h-15 items-center gap-2">
          <h2 id="provider-picker-title" class="min-w-0 flex-1 text-base font-semibold">
            添加提供商
          </h2>
          <button
            type="button"
            aria-label="关闭"
            title="关闭"
            class="press grid h-9 w-9 shrink-0 place-items-center rounded-lg text-slate-600 hover:bg-panel focus-visible:ring-2 focus-visible:ring-brand-400"
            @click="close"
          >
            <X :size="18" aria-hidden="true" />
          </button>
        </div>
        <div class="relative mb-3">
          <Search
            :size="16"
            class="pointer-events-none absolute top-1/2 left-3 -translate-y-1/2 text-slate-400"
            aria-hidden="true"
          />
          <input
            ref="searchEl"
            v-model="query"
            type="search"
            aria-label="搜索提供商"
            placeholder="搜索提供商"
            autocomplete="off"
            spellcheck="false"
            class="dialog-field-control pl-9"
          />
        </div>
      </header>
    </template>

    <div class="px-3 py-3 sm:px-4">
      <ul v-if="filtered.length" class="space-y-1">
        <li v-for="preset in filtered" :key="preset.id">
          <button
            type="button"
            class="press flex min-h-12 w-full items-center gap-3 rounded-lg px-3 py-2 text-left text-sm font-medium text-slate-800 hover:bg-brand-50 focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-brand-400"
            @click="emit('select', preset)"
          >
            <span class="grid h-5 w-5 shrink-0 place-items-center" aria-hidden="true">
              <img
                v-if="preset.icon"
                :src="preset.icon"
                alt=""
                class="h-full w-full object-contain"
              />
              <Server v-else :size="17" class="text-brand-600" />
            </span>
            <span class="min-w-0 flex-1 wrap-anywhere">{{ preset.name }}</span>
            <ChevronRight :size="16" class="shrink-0 text-slate-400" aria-hidden="true" />
          </button>
        </li>
      </ul>
      <p v-else class="pt-6 text-center text-sm text-slate-500" role="status">没有匹配的提供商</p>
    </div>

    <template #footer>
      <footer
        class="flex shrink-0 flex-wrap justify-end gap-2 border-t border-slate-100 px-4 py-3 sm:px-5"
      >
        <button
          type="button"
          class="press h-10 rounded-lg px-3 text-sm text-slate-600 hover:bg-panel"
          @click="close"
        >
          取消
        </button>
        <button
          type="button"
          class="press inline-flex min-h-10 items-center gap-1.5 rounded-lg bg-brand-300 px-3 text-sm font-medium text-brand-800 hover:bg-brand-350"
          @click="emit('select', null)"
        >
          <Plus :size="16" aria-hidden="true" />
          自定义提供商
        </button>
      </footer>
    </template>
  </AdaptiveDialog>
</template>

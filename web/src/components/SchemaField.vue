<script setup lang="ts">
import { computed, nextTick, ref, useId, watch } from 'vue'
import { Copy, Plus, X } from 'lucide-vue-next'
import SelectField from '@/components/SelectField.vue'
import ToggleSwitch from '@/components/ToggleSwitch.vue'
import FormNotice from '@/components/FormNotice.vue'
import type { SchemaField, SchemaValue } from '@/lib/api'

const props = defineProps<{
  field: SchemaField
  modelValue: SchemaValue
  error?: string
  compact?: boolean
}>()

const emit = defineEmits<{ 'update:modelValue': [value: SchemaValue] }>()

const inputId = useId()
const errorId = `${inputId}-error`
const secretInput = ref<HTMLInputElement>()
const replacing = ref(false)
const secretDraft = ref('')
let secretOriginal = ''

const tagList = computed(() =>
  Array.isArray(props.modelValue) ? (props.modelValue as string[]) : [],
)
const draftTag = ref('')

const numberText = ref(String(props.modelValue ?? ''))
watch(
  () => props.modelValue,
  (value) => {
    const next = String(value ?? '')
    if (next !== numberText.value) numberText.value = next
  },
)

const textValue = computed(() => (typeof props.modelValue === 'string' ? props.modelValue : ''))

function update(value: SchemaValue) {
  emit('update:modelValue', value)
}

function onNumberInput(event: Event) {
  const raw = (event.target as HTMLInputElement).value.replace(/\D/g, '')
  numberText.value = raw
  update(raw ? Number(raw) : 0)
}

function onCompactNumberInput(event: Event) {
  const value = (event.target as HTMLInputElement).valueAsNumber
  update(Number.isFinite(value) ? value : null)
}

function addTag() {
  const next = draftTag.value.trim()
  if (!next) return
  if (!tagList.value.includes(next)) update([...tagList.value, next])
  draftTag.value = ''
}

function removeTag(tag: string) {
  update(tagList.value.filter((item) => item !== tag))
}

function startReplace() {
  secretOriginal = typeof props.modelValue === 'string' ? props.modelValue : ''
  secretDraft.value = ''
  replacing.value = true
  void nextTick(() => secretInput.value?.focus())
}

function onSecretInput(event: Event) {
  secretDraft.value = (event.target as HTMLInputElement).value
  update(secretDraft.value)
}

function cancelReplace() {
  replacing.value = false
  secretDraft.value = ''
  update(secretOriginal)
}

async function copyValue() {
  const text = String(props.modelValue ?? '')
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
  } catch {
    // 剪贴板不可用时静默失败，用户仍然可以手动选中复制。
  }
}
</script>

<template>
  <div
    class="grid min-w-0 items-start gap-y-1.5"
    :class="[
      compact ? 'py-2.5' : 'py-3.5 lg:grid-cols-[var(--settings-label-width,190px)_minmax(0,1fr)] lg:gap-x-8 lg:gap-y-2',
      field.type === 'switch'
        ? 'grid-cols-[minmax(0,1fr)_auto] items-center gap-x-3'
        : 'grid-cols-1',
    ]"
  >
    <div>
      <label :for="inputId" class="flex items-center gap-1 text-sm text-slate-700" :class="compact ? '' : 'min-h-8 md:h-9'">
        {{ field.label }}<span v-if="field.required" class="text-red-400">*</span>
        <span v-else-if="compact && field.type === 'secret'" class="text-xs text-slate-500">可选</span>
      </label>
      <p v-if="field.help" class="mt-1 text-[11.5px] leading-relaxed text-slate-400">
        {{ field.help }}
      </p>
    </div>

    <div class="flex min-w-0 flex-col" :class="compact ? '' : 'lg:items-end'">
      <textarea
        v-if="field.type === 'textarea'"
        :value="textValue"
        rows="3"
        :disabled="field.disabled"
        :placeholder="field.placeholder ?? undefined"
        :id="inputId"
        :aria-invalid="Boolean(error)"
        :aria-describedby="error ? errorId : undefined"
        class="w-full resize-none rounded-lg border border-slate-200 bg-white px-3.5 py-2.5 text-[13px] leading-relaxed text-slate-800 outline-none transition duration-150 placeholder:text-slate-300 focus:border-brand-400 focus:ring-4 focus:ring-brand-300/25 disabled:cursor-not-allowed disabled:bg-panel disabled:text-slate-400 md:max-w-120"
        @input="update(($event.target as HTMLTextAreaElement).value)"
      ></textarea>

      <input
        v-else-if="field.type === 'secret' && compact"
        :id="inputId"
        :value="textValue"
        type="password"
        autocomplete="new-password"
        :disabled="field.disabled"
        :aria-invalid="Boolean(error)"
        :aria-describedby="error ? errorId : undefined"
        class="dialog-field-control"
        @input="update(($event.target as HTMLInputElement).value)"
      />

      <div v-else-if="field.type === 'secret'" class="flex w-full items-center gap-2 md:max-w-95">
        <template v-if="replacing">
          <input
            :id="inputId"
            ref="secretInput"
            :value="secretDraft"
            type="password"
            autocomplete="new-password"
            :disabled="field.disabled"
            :aria-invalid="Boolean(error)"
            :aria-describedby="error ? errorId : undefined"
            class="h-11 min-w-0 flex-1 rounded-lg border border-slate-200 bg-white px-3 font-mono text-[12px] text-slate-800 outline-none transition duration-150 focus:border-brand-400 focus:ring-4 focus:ring-brand-300/25 md:h-9"
            @input="onSecretInput"
          />
          <button
            type="button"
            class="h-11 shrink-0 px-2 text-[12px] text-slate-400 transition-colors hover:text-slate-600 md:h-9"
            @click="cancelReplace"
          >
            取消
          </button>
        </template>
        <template v-else>
          <div
            class="flex h-11 min-w-0 flex-1 items-center rounded-lg border border-slate-200 bg-white px-3 md:h-9"
          >
            <span class="truncate font-mono text-[12px] text-slate-500">{{ modelValue }}</span>
          </div>
          <button
            v-if="!field.disabled"
            type="button"
            class="press h-11 shrink-0 rounded-lg border border-slate-200 bg-white px-3 text-[12px] text-slate-600 hover:bg-panel md:h-9 md:px-2.5"
            @click="startReplace"
          >
            替换
          </button>
        </template>
      </div>

      <div
        v-else-if="field.type === 'readonly'"
        class="flex w-full items-center gap-2 md:max-w-105"
      >
        <div
          class="flex h-11 min-w-0 flex-1 items-center rounded-lg border border-dashed border-slate-200 bg-panel/60 px-3 md:h-9"
        >
          <span class="truncate font-mono text-[12px] text-slate-500">{{ modelValue }}</span>
        </div>
        <button
          type="button"
          class="grid h-11 w-11 shrink-0 place-items-center rounded-lg border border-slate-200 bg-white text-slate-400 transition-colors hover:bg-panel hover:text-slate-600 md:h-9 md:w-9"
          title="复制"
          @click="copyValue"
        >
          <Copy :size="12" />
        </button>
      </div>

      <div
        v-else-if="field.type === 'switch'"
        class="flex min-h-11 items-center justify-end md:h-9"
      >
        <ToggleSwitch
          :model-value="modelValue === true"
          :disabled="field.disabled"
          :label="field.label"
          @update:model-value="update($event)"
        />
      </div>

      <select
        v-else-if="field.type === 'select' && compact"
        :id="inputId"
        :value="textValue"
        :disabled="field.disabled"
        :aria-invalid="Boolean(error)"
        :aria-describedby="error ? errorId : undefined"
        class="h-11 w-full rounded-lg border border-slate-200 bg-white px-3 text-sm outline-none focus:border-brand-400 focus:ring-2 focus:ring-brand-100 aria-invalid:border-red-400"
        @change="update(($event.target as HTMLSelectElement).value)"
      >
        <option v-for="option in field.options" :key="option.value" :value="option.value">{{ option.label }}</option>
      </select>

      <div v-else-if="field.type === 'select'" class="w-full md:max-w-55">
        <SelectField
          :model-value="String(modelValue ?? '')"
          :options="field.options ?? []"
          :label="field.label"
          :disabled="field.disabled"
          @update:model-value="update($event)"
        />
      </div>

      <div v-else-if="field.type === 'tags'" class="w-full md:max-w-105">
        <div class="flex flex-wrap items-center gap-1.5">
          <span
            v-for="tag in tagList"
            :key="tag"
            class="inline-flex items-center gap-1 rounded-md bg-panel px-2 py-1 font-mono text-[11.5px] text-slate-600"
          >
            {{ tag }}
            <button
              type="button"
              class="text-slate-300 transition-colors hover:text-slate-500"
              @click="removeTag(tag)"
            >
              <X :size="11" />
            </button>
          </span>
          <span v-if="!field.disabled" class="flex items-center">
            <input
              v-model="draftTag"
              :placeholder="tagList.length ? '添加' : (field.placeholder ?? undefined)"
              class="h-9 w-24 rounded-md border border-dashed border-slate-200 bg-transparent px-1.5 text-[11.5px] text-slate-700 outline-none transition-colors placeholder:text-slate-300 focus:border-brand-400 md:h-7"
              @keydown.enter.prevent="addTag"
            />
            <button
              type="button"
              class="grid h-9 w-9 place-items-center rounded-md text-slate-300 transition-colors hover:bg-panel hover:text-slate-500 md:h-7 md:w-7"
              @click="addTag"
            >
              <Plus :size="12" />
            </button>
          </span>
        </div>
      </div>

      <div v-else-if="field.type === 'number'" class="w-full md:max-w-37.5">
        <span class="relative block">
          <input
            :id="inputId"
            :value="compact ? modelValue : numberText"
            :type="compact ? 'number' : 'text'"
            :inputmode="compact ? 'decimal' : 'numeric'"
            :step="compact ? 'any' : undefined"
            :disabled="field.disabled"
            :placeholder="field.placeholder ?? undefined"
            :aria-invalid="Boolean(error)"
            :aria-describedby="error ? errorId : undefined"
            class="h-11 w-full rounded-lg border border-slate-200 bg-white px-3 text-[13px] tabular-nums text-slate-800 outline-none transition duration-150 placeholder:text-slate-300 focus:border-brand-400 focus:ring-4 focus:ring-brand-300/25 disabled:cursor-not-allowed disabled:bg-panel disabled:text-slate-400 aria-invalid:border-red-400 md:h-9"
            @input="compact ? onCompactNumberInput($event) : onNumberInput($event)"
          />
          <span
            v-if="field.unit"
            class="pointer-events-none absolute right-3 top-1/2 -translate-y-1/2 text-[11px] text-slate-400"
          >
            {{ field.unit }}
          </span>
        </span>
      </div>

      <input
        v-else
        :id="inputId"
        :value="textValue"
        type="text"
        :disabled="field.disabled"
        :placeholder="field.placeholder ?? undefined"
        :aria-invalid="Boolean(error)"
        :aria-describedby="error ? errorId : undefined"
        :class="compact ? 'dialog-field-control' : 'h-11 w-full rounded-lg border border-slate-200 bg-white px-3 text-[13px] text-slate-800 outline-none transition duration-150 placeholder:text-slate-300 focus:border-brand-400 focus:ring-4 focus:ring-brand-300/25 disabled:cursor-not-allowed disabled:bg-panel disabled:text-slate-400 aria-invalid:border-red-400 md:h-9 md:max-w-95'"
        @input="update(($event.target as HTMLInputElement).value)"
      />
      <FormNotice :id="errorId" :message="error" class="w-full" :class="compact ? '' : 'md:max-w-95'" v-slot="{ message }">
        <p class="break-words pt-1.5 text-xs text-red-700">{{ message }}</p>
      </FormNotice>
    </div>
  </div>
</template>

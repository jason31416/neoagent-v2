<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import AdaptiveDialog from '@/components/AdaptiveDialog.vue'
import { AlertCircle, ArrowLeft, Cable, ChevronRight, Loader2, Plus, X } from 'lucide-vue-next'
import { api, ApiError, type ChannelConfig, type ChannelType, type SchemaValue } from '@/lib/api'
import FormNotice from '@/components/FormNotice.vue'
import SchemaField from '@/components/SchemaField.vue'

const emit = defineEmits<{ created: [channel: ChannelConfig] }>()
const dialog = ref<InstanceType<typeof AdaptiveDialog>>()
const heading = ref<HTMLHeadingElement>()
const content = ref<HTMLElement>()
const opened = ref(false)
const closing = ref(false)
let createdChannel: ChannelConfig | undefined
const idInput = ref<HTMLInputElement>()
const picker = ref<HTMLElement>()
const types = ref<ChannelType[]>([])
const selected = ref<ChannelType>()
const drafts = ref(new Map<string, Record<string, SchemaValue>>())
const id = ref('')
const loading = ref(false)
const saving = ref(false)
const loadError = ref('')
const submitError = ref('')
const errors = ref<Record<string, string>>({})
const values = computed(() => selected.value && drafts.value.get(selected.value.id))
const hasDraft = computed(() =>
  Boolean(
    id.value ||
    (drafts.value.size &&
      [...drafts.value].some(([typeId, draft]) => {
        const type = types.value.find((entry) => entry.id === typeId)
        return type?.groups.some(({ fields }) =>
          fields.some((field) => JSON.stringify(draft[field.key]) !== JSON.stringify(field.value)),
        )
      })),
  ),
)
const busy = computed(() => saving.value || closing.value)
let loadVersion = 0

async function changeBody(change: () => void) {
  await dialog.value?.resize(change)
}

async function loadTypes() {
  const version = ++loadVersion
  await changeBody(() => {
    loading.value = true
    loadError.value = ''
  })
  if (version !== loadVersion || closing.value) return
  try {
    const result = await api.channelTypes()
    if (version !== loadVersion || closing.value) return
    await changeBody(() => {
      types.value = result.types
      loading.value = false
    })
  } catch (error) {
    if (version !== loadVersion || closing.value) return
    await changeBody(() => {
      loadError.value = error instanceof ApiError ? error.message : '未能加载频道类型'
      loading.value = false
    })
  }
}

async function open() {
  if (!dialog.value || opened.value) return
  id.value = ''
  drafts.value.clear()
  types.value = []
  selected.value = undefined
  errors.value = {}
  submitError.value = ''
  loadError.value = ''
  loading.value = true
  await nextTick()
  if (!dialog.value || opened.value) return
  if (!dialog.value.show()) return
  opened.value = true
  heading.value?.focus({ preventScroll: true })
  void loadTypes()
}

async function finish(channel?: ChannelConfig) {
  if (!opened.value || closing.value || (saving.value && !channel)) return
  createdChannel = channel
  closing.value = true
  loadVersion++
  await dialog.value?.close()
}

function onClosed() {
  loadVersion++
  opened.value = false
  drafts.value.clear()
  id.value = ''
  selected.value = undefined
  errors.value = {}
  submitError.value = ''
  closing.value = false
  const channel = createdChannel
  createdChannel = undefined
  if (channel) emit('created', channel)
}

async function selectType(type: ChannelType) {
  if (busy.value) return
  if (!drafts.value.has(type.id)) {
    drafts.value.set(
      type.id,
      Object.fromEntries(
        type.groups.flatMap(({ fields }) =>
          fields.map(({ key, value }) => [key, Array.isArray(value) ? [...value] : value]),
        ),
      ),
    )
  }
  await changeBody(() => {
    selected.value = type
    errors.value = {}
    submitError.value = ''
  })
  if (selected.value?.id !== type.id || closing.value) return
  const scrollArea = content.value?.parentElement
  if (scrollArea) scrollArea.scrollTop = 0
  idInput.value?.focus({ preventScroll: true })
}

async function back() {
  if (busy.value || !selected.value) return
  const previous = selected.value.id
  await changeBody(() => {
    selected.value = undefined
    errors.value = {}
    submitError.value = ''
  })
  if (selected.value || closing.value) return
  const button = [...(picker.value?.querySelectorAll<HTMLButtonElement>('button') ?? [])].find(
    (option) => option.dataset.type === previous,
  )
  button?.focus()
}

function updateField(key: string, value: SchemaValue) {
  if (values.value) values.value[key] = value
  delete errors.value[key]
}

async function submit() {
  const type = selected.value
  const draft = values.value
  if (!type || !draft || busy.value) return
  const fieldErrors: Record<string, string> = {}
  const name = id.value.trim()
  if (!name) fieldErrors.id = '请输入频道 ID'
  else if (!/^[A-Za-z0-9_-]+$/.test(name)) fieldErrors.id = '只能使用字母、数字、短横线和下划线'
  const fields = type.groups
    .flatMap((group) => group.fields)
    .filter((field) => !field.disabled && field.type !== 'readonly')
  const payload: Record<string, SchemaValue> = {}
  for (const field of fields) {
    const value = draft[field.key] ?? null
    payload[field.key] = value
    if (
      field.required &&
      (value === null ||
        (typeof value === 'string' && !value.trim()) ||
        (Array.isArray(value) && !value.length))
    ) {
      fieldErrors[field.key] = `请填写${field.label}`
    }
  }
  if (Object.keys(fieldErrors).length) {
    errors.value = fieldErrors
    submitError.value = ''
  } else {
    saving.value = true
    try {
      const { channel } = await api.createChannel({ id: name, type: type.id, values: payload })
      await finish(channel)
      return
    } catch (error) {
      errors.value = error instanceof ApiError ? error.fields : {}
      const knownKeys = new Set(['id', ...fields.map(({ key }) => key)])
      submitError.value = Object.keys(errors.value).some((key) => knownKeys.has(key))
        ? ''
        : error instanceof ApiError
          ? error.message
          : '未能添加频道，请重试'
    } finally {
      saving.value = false
    }
  }
  await nextTick()
  const invalid = content.value?.querySelector<HTMLElement>('[aria-invalid="true"]')
  invalid?.focus({ preventScroll: true })
  const scrollArea = content.value?.parentElement
  if (invalid && scrollArea) {
    const viewport = scrollArea.getBoundingClientRect()
    const field = invalid.getBoundingClientRect()
    if (field.top < viewport.top || field.bottom > viewport.bottom) {
      invalid.scrollIntoView({ block: 'nearest' })
    }
  }
}

onBeforeUnmount(() => {
  loadVersion++
})
defineExpose({ open, hasDraft })
</script>

<template>
  <AdaptiveDialog
    ref="dialog"
    labelledby="add-channel-title"
    :dismiss-disabled="saving"
    @closed="onClosed"
  >
    <template #header>
      <header
        class="flex min-h-15 shrink-0 items-center gap-2 border-b border-slate-100 px-4 sm:px-5"
      >
        <button
          v-if="selected"
          type="button"
          aria-label="返回类型列表"
          title="返回类型列表"
          :disabled="busy"
          class="icon-button"
          @click="back"
        >
          <ArrowLeft :size="18" aria-hidden="true" />
        </button>
        <h2
          id="add-channel-title"
          ref="heading"
          tabindex="-1"
          class="min-w-0 flex-1 break-words text-base font-semibold focus:outline-none"
        >
          {{ selected?.name ?? '添加频道' }}
        </h2>
        <button
          type="button"
          aria-label="关闭"
          title="关闭"
          :disabled="busy"
          class="icon-button"
          @click="finish()"
        >
          <X :size="18" aria-hidden="true" />
        </button>
      </header>
    </template>

    <div ref="content" class="flow-root">
      <form
        v-if="selected"
        id="add-channel-form"
        :key="selected.id"
        class="step-content px-5 py-4 sm:px-6"
        novalidate
        @submit.prevent="submit"
      >
        <fieldset :disabled="busy" class="min-w-0">
          <label for="new-channel-id" class="mb-1.5 flex items-center gap-1 text-sm text-slate-700">
            频道 ID <span class="text-red-400" aria-hidden="true">*</span>
          </label>
          <input
            id="new-channel-id"
            ref="idInput"
            v-model="id"
            type="text"
            required
            spellcheck="false"
            autocapitalize="off"
            autocomplete="off"
            placeholder="home"
            :aria-invalid="Boolean(errors.id)"
            :aria-describedby="errors.id ? 'new-channel-id-error' : undefined"
            class="dialog-field-control"
            @input="delete errors.id"
          />
          <FormNotice id="new-channel-id-error" :message="errors.id" v-slot="{ message }">
            <p class="break-words pt-1.5 text-xs text-red-700">{{ message }}</p>
          </FormNotice>
          <section
            v-for="group in selected.groups"
            :key="group.id"
            class="mt-4 border-t border-slate-100 pt-3"
          >
            <h3 class="text-sm font-medium text-slate-800">{{ group.title }}</h3>
            <SchemaField
              v-for="field in group.fields"
              :key="field.key"
              :field="field"
              :model-value="values?.[field.key] ?? null"
              :error="errors[field.key]"
              compact
              @update:model-value="updateField(field.key, $event)"
            />
          </section>
        </fieldset>
      </form>

      <div
        v-else
        ref="picker"
        class="step-content flex min-h-22 flex-col justify-center px-3 py-3 sm:px-4"
      >
        <div
          v-if="loading"
          role="status"
          class="flex min-h-16 items-center justify-center gap-2 text-sm text-slate-500"
        >
          <Loader2 :size="16" class="animate-spin" aria-hidden="true" /> 正在加载
        </div>
        <div v-else-if="loadError" class="flex min-h-16 flex-wrap items-center gap-2 px-2">
          <p role="alert" class="min-w-0 flex-1 break-words text-sm text-red-700">
            {{ loadError }}
          </p>
          <button
            type="button"
            class="press h-10 rounded-lg px-3 text-sm font-medium text-brand-800 hover:bg-brand-50"
            @click="loadTypes"
          >
            重试
          </button>
        </div>
        <p v-else-if="!types.length" class="px-2 py-4 text-sm text-slate-500">没有可用的频道类型</p>
        <ul v-else class="space-y-1">
          <li v-for="type in types" :key="type.id">
            <button
              type="button"
              :data-type="type.id"
              :disabled="busy"
              class="press flex min-h-12 w-full items-center gap-3 rounded-lg px-3 py-2 text-left text-sm font-medium text-slate-800 hover:bg-brand-50 focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-brand-400"
              @click="selectType(type)"
            >
              <Cable :size="17" class="shrink-0 text-brand-600" aria-hidden="true" />
              <span class="min-w-0 flex-1 break-words">{{ type.name }}</span>
              <ChevronRight :size="16" class="shrink-0 text-slate-400" aria-hidden="true" />
            </button>
          </li>
        </ul>
      </div>
    </div>

    <template #footer>
      <footer class="shrink-0 border-t border-slate-100 px-5 sm:px-6">
        <FormNotice v-if="selected" :message="submitError" v-slot="{ message }">
          <div class="pt-3">
            <div
              class="flex max-h-[18dvh] items-start gap-2 overflow-y-auto rounded-lg bg-red-50 px-3 py-2 text-sm text-red-700"
            >
              <AlertCircle :size="16" class="mt-0.5 shrink-0" aria-hidden="true" />
              <span class="min-w-0 break-words">{{ message }}</span>
            </div>
          </div>
        </FormNotice>
        <div class="flex justify-end gap-2 py-3">
          <button
            type="button"
            class="press h-10 rounded-lg px-3 text-sm text-slate-600 hover:bg-panel disabled:opacity-50"
            :disabled="busy"
            @click="finish()"
          >
            取消
          </button>
          <button
            v-if="selected"
            type="submit"
            form="add-channel-form"
            class="press flex h-10 w-24 items-center justify-center gap-1.5 rounded-lg bg-brand-300 text-sm font-medium text-brand-800 hover:bg-brand-350 disabled:opacity-60"
            :disabled="busy"
          >
            <Loader2 v-if="saving" :size="15" class="animate-spin" aria-hidden="true" />
            <Plus v-else :size="15" aria-hidden="true" />
            {{ saving ? '添加中' : '添加' }}
          </button>
        </div>
      </footer>
    </template>
  </AdaptiveDialog>
</template>

<style scoped>
@reference '@/assets/main.css';

.icon-button {
  @apply grid h-9 w-9 shrink-0 place-items-center rounded-lg text-slate-600 hover:bg-panel focus-visible:ring-2 focus-visible:ring-brand-400 disabled:opacity-50;
}

.step-content {
  animation: step-in 160ms ease-out both;
}

@keyframes step-in {
  from {
    opacity: 0;
  }
  to {
    opacity: 1;
  }
}

@media (prefers-reduced-motion: reduce) {
  .step-content {
    animation: none;
  }
}
</style>

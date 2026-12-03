<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import { AlertTriangle, Cable, Loader2, Plus, Save, Undo2 } from 'lucide-vue-next'
import { api, ApiError, type ChannelConfig, type SchemaValue } from '@/lib/api'
import { useConfirm } from '@/lib/confirm'
import { usePressTilt } from '@/lib/usePressTilt'
import AddChannelDialog from '@/components/AddChannelDialog.vue'
import ConfirmDialog from '@/components/ConfirmDialog.vue'
import SchemaField from '@/components/SchemaField.vue'
import ToggleSwitch from '@/components/ToggleSwitch.vue'

const channels = ref<ChannelConfig[]>([])
const draft = ref<ChannelConfig>()
const addDialog = ref<InstanceType<typeof AddChannelDialog>>()
const editForm = ref<HTMLFormElement>()
const detailHeading = ref<HTMLHeadingElement>()
const loading = ref(true)
const saving = ref(false)
const loadError = ref('')
const saveError = ref('')
const fieldErrors = ref<Record<string, string>>({})
const editorVersion = ref(0)
const { confirmState, askConfirm, answerConfirm } = useConfirm()
const {
  start: startPress,
  end: endPress,
  styleFor: pressStyle,
  dispose: disposePress,
} = usePressTilt()

const active = computed(() => channels.value.find((channel) => channel.id === draft.value?.id))
const changes = computed<Record<string, SchemaValue>>(() => {
  if (!active.value || !draft.value) return {}
  const patch: Record<string, SchemaValue> = {}
  if (active.value.enabled !== draft.value.enabled) patch.enabled = draft.value.enabled
  const previous = new Map(
    active.value.groups.flatMap(({ fields }) =>
      fields.map((field) => [field.key, field.value] as const),
    ),
  )
  for (const { fields } of draft.value.groups) {
    for (const field of fields) {
      if (field.disabled || field.type === 'readonly') continue
      if (JSON.stringify(previous.get(field.key)) !== JSON.stringify(field.value))
        patch[field.key] = field.value
    }
  }
  return patch
})
const dirty = computed(() => Object.keys(changes.value).length > 0)
const busy = computed(() => loading.value || saving.value)

function statusOf(channel: ChannelConfig) {
  if (channel.status === 'running') return { label: '已连接', color: 'bg-emerald-500' }
  if (!channel.enabled && !channel.restartRequired)
    return { label: '未启用', color: 'bg-slate-300' }
  if (channel.status === 'error') return { label: '连接失败', color: 'bg-red-500' }
  return { label: '未连接', color: 'bg-slate-400' }
}

function select(channel?: ChannelConfig) {
  draft.value = channel ? (JSON.parse(JSON.stringify(channel)) as ChannelConfig) : undefined
  fieldErrors.value = {}
  saveError.value = ''
  editorVersion.value++
}

async function canLeaveDraft() {
  if (!dirty.value) return true
  return askConfirm({ title: '放弃未保存的更改？', confirmText: '放弃', danger: true })
}

async function switchChannel(channel: ChannelConfig) {
  if (busy.value || channel.id === draft.value?.id || !(await canLeaveDraft())) return
  select(channel)
}

async function addChannel() {
  if (busy.value || !(await canLeaveDraft())) return
  select(active.value)
  await nextTick()
  addDialog.value?.open()
}

async function onCreated(channel: ChannelConfig) {
  channels.value = [...channels.value, channel].sort((a, b) => a.name.localeCompare(b.name))
  select(channel)
  await nextTick()
  detailHeading.value?.focus()
}

function errorMessage(error: unknown) {
  return error instanceof ApiError ? error.message : '操作未完成，请重试'
}

async function load() {
  loading.value = true
  loadError.value = ''
  try {
    const { channels: entries } = await api.channels()
    channels.value = entries
    select(entries.find((channel) => channel.id === draft.value?.id) ?? entries[0])
  } catch (error) {
    loadError.value = errorMessage(error)
  } finally {
    loading.value = false
  }
}

async function save() {
  const current = draft.value
  if (!current || !dirty.value || busy.value) return
  saving.value = true
  fieldErrors.value = {}
  saveError.value = ''
  try {
    const { channel } = await api.saveChannel(current.id, changes.value)
    channels.value = channels.value.map((entry) => (entry.id === channel.id ? channel : entry))
    select(channel)
  } catch (error) {
    if (error instanceof ApiError) fieldErrors.value = error.fields
    const keys = new Set([
      'enabled',
      ...current.groups.flatMap(({ fields }) => fields.map(({ key }) => key)),
    ])
    if (!Object.keys(fieldErrors.value).some((key) => keys.has(key)))
      saveError.value = errorMessage(error)
  } finally {
    saving.value = false
  }
  await nextTick()
  editForm.value?.querySelector<HTMLElement>('[aria-invalid="true"]')?.focus()
}

function updateField(key: string, value: SchemaValue) {
  const field = draft.value?.groups
    .flatMap((group) => group.fields)
    .find((item) => item.key === key)
  if (field) field.value = value
  delete fieldErrors.value[key]
}

function setEnabled(enabled: boolean) {
  if (draft.value) draft.value.enabled = enabled
  delete fieldErrors.value.enabled
}

function handleBeforeUnload(event: BeforeUnloadEvent) {
  if (!dirty.value && !saving.value && !addDialog.value?.hasDraft) return
  event.preventDefault()
  event.returnValue = ''
}

onBeforeRouteLeave(async () => !saving.value && (await canLeaveDraft()))
onMounted(() => {
  window.addEventListener('beforeunload', handleBeforeUnload)
  void load()
})
onBeforeUnmount(() => {
  window.removeEventListener('beforeunload', handleBeforeUnload)
  disposePress()
})
</script>

<template>
  <div class="animate-fade-in">
    <div
      v-if="loading"
      class="mt-6 grid gap-5 lg:grid-cols-[15rem_minmax(0,1fr)]"
      role="status"
      aria-label="正在加载频道"
    >
      <div class="h-11 animate-pulse rounded-lg bg-panel"></div>
      <div class="h-48 animate-pulse rounded-lg bg-panel"></div>
    </div>

    <div
      v-else-if="loadError"
      role="alert"
      class="mt-6 flex items-center gap-2 rounded-lg bg-red-50 px-4 py-3 text-sm text-red-700"
    >
      <AlertTriangle :size="16" class="shrink-0" aria-hidden="true" />
      <span class="min-w-0 flex-1">{{ loadError }}</span>
      <button
        type="button"
        class="shrink-0 rounded-md px-2 py-1 font-medium hover:bg-red-100"
        @click="load"
      >
        重试
      </button>
    </div>

    <div
      v-else-if="!draft || !active"
      class="mt-6 flex flex-col items-center border-y border-slate-100 px-4 py-16 text-center"
    >
      <Cable :size="26" class="text-slate-400" aria-hidden="true" />
      <p class="mt-3 text-sm font-medium text-slate-700">还没有频道</p>
      <button
        type="button"
        class="press channel-add-button mt-4 inline-flex h-10 items-center gap-1.5 rounded-lg bg-brand-300 px-3.5 text-sm font-medium text-brand-800 hover:bg-brand-350"
        @click="addChannel"
      >
        <Plus :size="16" aria-hidden="true" />
        添加频道
      </button>
    </div>

    <div
      v-else
      class="mt-6 grid min-w-0 items-start gap-5 lg:grid-cols-[15rem_minmax(0,1fr)] lg:gap-8"
    >
      <div class="flex min-w-0 flex-col gap-2 lg:border-r lg:border-hairline lg:pr-4">
        <nav
          aria-label="频道列表"
          class="scroll-thin flex min-w-0 gap-1 overflow-x-auto pb-1 lg:flex-col"
        >
          <button
            v-for="channel in channels"
            :key="channel.id"
            type="button"
            :aria-current="channel.id === active.id ? 'true' : undefined"
            :disabled="saving"
            class="press-tilt inline-flex min-h-11 max-w-64 shrink-0 items-center gap-2 rounded-lg px-3 text-left text-sm disabled:opacity-60 lg:w-full"
            :class="
              channel.id === active.id
                ? 'bg-brand-50 font-medium text-brand-800'
                : 'text-slate-700 hover:bg-panel'
            "
            :style="pressStyle(channel.id)"
            @pointerdown="startPress(channel.id, $event)"
            @pointerup="endPress"
            @pointerleave="endPress"
            @pointercancel="endPress"
            @click="switchChannel(channel)"
          >
            <Cable :size="15" class="shrink-0 text-slate-500" aria-hidden="true" />
            <span class="min-w-0 flex-1 truncate" :title="channel.name">{{ channel.name }}</span>
            <span
              class="flex shrink-0 items-center gap-1.5 whitespace-nowrap text-xs text-slate-600"
            >
              <span
                class="h-1.5 w-1.5 rounded-full"
                :class="statusOf(channel).color"
                aria-hidden="true"
              ></span>
              {{ statusOf(channel).label }}
            </span>
          </button>
          <button
            type="button"
            :disabled="busy"
            class="press ml-3 inline-flex min-h-11 max-w-64 shrink-0 items-center gap-2 rounded-lg px-3 text-sm text-slate-500 hover:bg-panel hover:text-slate-700 disabled:cursor-default disabled:opacity-50 lg:ml-0 lg:mt-3 lg:w-full"
            @click="addChannel"
          >
            <Plus :size="15" :stroke-width="2.2" aria-hidden="true" />
            添加频道
          </button>
        </nav>
      </div>

      <form ref="editForm" class="w-full min-w-0 max-w-xl" @submit.prevent="save">
        <div class="flex flex-wrap items-center justify-between gap-x-4 gap-y-3 pb-4 sm:px-4">
          <div class="min-w-0">
            <h2
              ref="detailHeading"
              tabindex="-1"
              class="break-words text-[22px] font-semibold text-slate-900 focus:outline-none"
            >
              {{ active.name }}
            </h2>
            <p class="mt-0.5 text-sm text-slate-600">{{ active.typeName ?? active.type }}</p>
          </div>
          <div>
            <div class="flex items-center gap-2">
              <span class="text-sm text-slate-700">启用</span>
              <ToggleSwitch
                :model-value="draft.enabled"
                :disabled="saving"
                :label="`启用 ${active.name}`"
                @update:model-value="setEnabled"
              />
            </div>
            <p v-if="fieldErrors.enabled" role="alert" class="mt-1 text-xs text-red-700">
              {{ fieldErrors.enabled }}
            </p>
          </div>
        </div>

        <fieldset
          :key="editorVersion"
          :disabled="saving"
          class="min-w-0 space-y-3 [--settings-label-width:7rem]"
        >
          <section v-for="group in draft.groups" :key="group.id" class="pt-3 pb-2 sm:px-4">
            <div class="flex items-center gap-2 pb-1">
              <span aria-hidden="true" class="h-4 w-1 shrink-0 rounded-full bg-brand-400"></span>
              <h3 class="text-sm font-semibold text-brand-800">{{ group.title }}</h3>
            </div>
            <SchemaField
              v-for="field in group.fields"
              :key="field.key"
              :field="field"
              :model-value="field.value"
              :error="fieldErrors[field.key]"
              @update:model-value="updateField(field.key, $event)"
            />
          </section>
        </fieldset>

        <div class="flex flex-wrap items-center gap-3 py-3 sm:px-4">
          <div class="min-w-0 grow text-xs" aria-live="polite">
            <p v-if="saveError" class="text-red-700" role="alert">{{ saveError }}</p>
            <p v-else-if="active.restartRequired" class="text-shadow-yellow-200">
              已保存，重启后生效
            </p>
          </div>
          <div class="ml-auto flex shrink-0 gap-1.5">
            <button
              type="button"
              :disabled="!dirty || saving"
              class="press grid h-11 w-11 place-items-center rounded-lg text-slate-500 hover:bg-panel hover:text-slate-800 disabled:cursor-default disabled:opacity-40 disabled:hover:bg-transparent sm:h-9 sm:w-9"
              aria-label="撤销更改"
              title="撤销更改"
              @click="select(active)"
            >
              <Undo2 :size="15" aria-hidden="true" />
            </button>
            <button
              type="submit"
              :disabled="!dirty || saving"
              class="press inline-flex h-11 min-w-27 items-center justify-center gap-1.5 rounded-lg bg-brand-300 px-3 text-[13px] font-medium text-brand-800 hover:bg-brand-350 disabled:cursor-default disabled:opacity-40 disabled:hover:bg-brand-300 disabled:hover:text-brand-800 sm:h-9"
            >
              <Loader2 v-if="saving" :size="14" class="animate-spin" aria-hidden="true" />
              <Save v-else :size="14" aria-hidden="true" />
              {{ saving ? '保存中' : '保存更改' }}
            </button>
          </div>
        </div>
      </form>
    </div>

    <AddChannelDialog ref="addDialog" @created="onCreated" />
    <ConfirmDialog
      :open="!!confirmState"
      :title="confirmState?.title ?? ''"
      :confirm-text="confirmState?.confirmText"
      :danger="confirmState?.danger"
      @confirm="answerConfirm(true)"
      @cancel="answerConfirm(false)"
    />
  </div>
</template>

<style scoped>
.channel-add-button {
  transition:
    background-color 120ms ease-out,
    transform 90ms ease,
    opacity 120ms ease-out;
}
</style>

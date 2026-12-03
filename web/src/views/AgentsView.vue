<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import {
  AlertTriangle,
  Bot,
  Check,
  ChevronDown,
  ChevronUp,
  Info,
  Link2,
  Loader2,
  MessageCircle,
  Plus,
  Save,
  Trash2,
  Undo2,
  Users,
  Wrench,
  X,
} from 'lucide-vue-next'
import {
  api,
  ApiError,
  type AgentConfig,
  type AgentHandleMode,
  type AgentInput,
  type AgentModelSpec,
  type ChannelConfig,
  type ModelProvider,
  type RecentChatInfo,
  type ToolInfo,
} from '@/lib/api'
import { useConfirm } from '@/lib/confirm'
import { usePressTilt } from '@/lib/usePressTilt'
import ConfirmDialog from '@/components/ConfirmDialog.vue'
import SelectField from '@/components/SelectField.vue'

type InterfaceKind = 'private' | 'group' | 'custom'

interface DraftFallback {
  uid: string
  model: string
  reasoningEffort: string
}

interface DraftInterface {
  uid: string
  kind: InterfaceKind
  channelId: string
  target: string
  rawKey: string
  handleMode: AgentHandleMode
}

interface DraftAgent {
  primaryModel: string
  primaryEffort: string
  fallbacks: DraftFallback[]
  interfaces: DraftInterface[]
  identity: string
  allowedTools: string[]
}

const kindOptions: ReadonlyArray<{ value: 'private' | 'group'; label: string }> = [
  { value: 'private', label: '私聊' },
  { value: 'group', label: '群聊' },
]

const agents = ref<AgentConfig[]>([])
const tools = ref<ToolInfo[]>([])
const recentChats = ref<RecentChatInfo[]>([])
const baseSystemPrompt = ref('')
const channels = ref<ChannelConfig[]>([])
const providers = ref<ModelProvider[]>([])

const loading = ref(true)
const reloading = ref(false)
const loadError = ref('')
const saving = ref(false)
const deleting = ref(false)
const showSaved = ref(false)
const saveError = ref('')
const savedNote = ref('')

const activeId = ref<string | null>(null)
const draft = ref<DraftAgent>(blankDraft())
const baseline = ref('')
const showBasePrompt = ref(false)
const detailTool = ref<ToolInfo | null>(null)
const recentQuery = ref('')
const pickerOpen = ref(false)
const expandedChannels = ref<string[]>([])
const manualOpen = ref(false)
const manualChannel = ref('')
const manualKind = ref<'private' | 'group'>('private')
const manualTarget = ref('')
const manualError = ref('')
const manualInput = ref<HTMLInputElement | null>(null)

const creating = ref(false)
const newId = ref('')
const createError = ref('')
const createInput = ref<HTMLInputElement | null>(null)

const { confirmState, askConfirm, answerConfirm } = useConfirm()
const {
  start: startPress,
  end: endPress,
  styleFor: pressStyle,
  dispose: disposePress,
} = usePressTilt()

let uidSeq = 0
let savedTimer: number | undefined
let createVersion = 0

const active = computed(() => agents.value.find((agent) => agent.id === activeId.value))
const busy = computed(() => loading.value || reloading.value || saving.value || deleting.value)
const dirty = computed(() => hasDraft.value && snapshot() !== baseline.value)
const hasDraft = computed(() => activeId.value !== null)

const modelOptions = computed(() => {
  const list: { value: string; label: string }[] = []
  for (const provider of providers.value) {
    for (const model of provider.models) {
      list.push({
        value: `${provider.id}/${model.id}`,
        label: `${provider.name} / ${model.displayName || model.id}`,
      })
    }
  }
  return list
})

const unknownTools = computed(() =>
  draft.value.allowedTools.filter((name) => !tools.value.some((tool) => tool.name === name)),
)

const savedNoteText = computed(() => savedNote.value || (showSaved.value ? '已保存' : ''))

function nextUid(): string {
  uidSeq += 1
  return `row-${uidSeq}`
}

function blankDraft(): DraftAgent {
  return {
    primaryModel: '',
    primaryEffort: '',
    fallbacks: [],
    interfaces: [],
    identity: '',
    allowedTools: [],
  }
}

function toDraftModel(spec: AgentModelSpec): { model: string; reasoningEffort: string } {
  return { model: spec.model, reasoningEffort: spec.reasoningEffort ?? '' }
}

function splitChatKey(
  key: string,
): { channelId: string; kind: 'private' | 'group'; target: string } | null {
  const parts = key.split(':')
  if (parts.length !== 3) return null
  const channelId = parts[0] ?? ''
  const kind = parts[1] ?? ''
  const target = parts[2] ?? ''
  if (!channelId || !target || (kind !== 'private' && kind !== 'group')) return null
  return { channelId, kind, target }
}

function parseInterfaceKey(key: string, handleMode: AgentHandleMode): DraftInterface {
  const base = {
    uid: nextUid(),
    handleMode,
    channelId: '',
    target: '',
    rawKey: '',
    kind: 'chat' as InterfaceKind,
  }
  if (key.startsWith('chat-')) {
    const parsed = splitChatKey(key.slice(5))
    if (parsed) {
      return { ...base, kind: parsed.kind, channelId: parsed.channelId, target: parsed.target }
    }
  }
  return { ...base, kind: 'custom', rawKey: key }
}

function interfaceKey(row: DraftInterface): string {
  if (row.kind === 'custom') return row.rawKey.trim()
  if (!row.channelId.trim()) return ''
  const target = row.target.trim()
  if (!target) return ''
  return `chat-${row.channelId.trim()}:${row.kind}:${target}`
}

function toDraft(agent: AgentConfig): DraftAgent {
  return {
    primaryModel: agent.model.model,
    primaryEffort: agent.model.reasoningEffort ?? '',
    fallbacks: agent.fallbackModels.map((spec) => ({ uid: nextUid(), ...toDraftModel(spec) })),
    interfaces: Object.entries(agent.boundInterfaces).map(([key, config]) =>
      parseInterfaceKey(key, config.handleMode),
    ),
    identity: agent.identity,
    allowedTools: [...agent.allowedTools],
  }
}

function toPayload(): AgentInput {
  const boundInterfaces: AgentInput['boundInterfaces'] = {}
  for (const row of draft.value.interfaces) {
    const key = interfaceKey(row)
    if (!key) continue
    boundInterfaces[key] = {
      handleMode: row.kind === 'private' ? 'ALWAYS' : row.handleMode,
    }
  }
  return {
    model: {
      model: draft.value.primaryModel.trim(),
      reasoningEffort: draft.value.primaryEffort.trim() || null,
    },
    fallbackModels: draft.value.fallbacks.map((row) => ({
      model: row.model.trim(),
      reasoningEffort: row.reasoningEffort.trim() || null,
    })),
    boundInterfaces,
    identity: draft.value.identity,
    allowedTools: [...draft.value.allowedTools].sort((a, b) => a.localeCompare(b)),
  }
}

function snapshot(): string {
  return JSON.stringify(toPayload())
}

function messageOf(error: unknown): string {
  if (error instanceof ApiError) return error.message
  return error instanceof Error ? error.message : '操作失败，请稍后再试'
}

function markSaved(note = '已保存') {
  savedNote.value = note
  showSaved.value = true
  if (savedTimer !== undefined) window.clearTimeout(savedTimer)
  savedTimer = window.setTimeout(() => {
    showSaved.value = false
    savedNote.value = ''
  }, 2000)
}

/* ------------------------------------------------------------------ models */

function modelOptionsFor(value: string) {
  const list = modelOptions.value
  if (value && !list.some((option) => option.value === value)) {
    return [...list, { value, label: `${value}（未找到）` }]
  }
  return list
}

function findModel(key: string) {
  const providerId = key.split('/')[0] ?? ''
  const modelId = key.split('/').slice(1).join('/')
  const provider = providers.value.find((item) => item.id === providerId)
  return provider?.models.find((item) => item.id === modelId)
}

function effortsFor(key: string): string[] {
  return findModel(key)?.reasoningEfforts ?? []
}

function modelMeta(key: string): string[] {
  const model = findModel(key)
  if (!model) return []
  const meta: string[] = []
  if (model.contextLength > 0)
    meta.push(`上下文 ${new Intl.NumberFormat('zh-CN').format(model.contextLength)}`)
  if (model.supportsImage) meta.push('支持图片')
  return meta
}

function setPrimaryModel(value: string) {
  draft.value.primaryModel = value
  if (!effortsFor(value).includes(draft.value.primaryEffort)) draft.value.primaryEffort = ''
}

function addFallback() {
  const model = modelOptions.value[0]?.value ?? ''
  draft.value.fallbacks.push({ uid: nextUid(), model, reasoningEffort: '' })
}

function setFallbackModel(row: DraftFallback, value: string) {
  row.model = value
  if (!effortsFor(value).includes(row.reasoningEffort)) row.reasoningEffort = ''
}

function moveFallback(index: number, delta: number) {
  const target = index + delta
  const list = draft.value.fallbacks
  if (target < 0 || target >= list.length) return
  const item = list[index]
  const other = list[target]
  if (!item || !other) return
  list[index] = other
  list[target] = item
}

function removeFallback(uid: string) {
  draft.value.fallbacks = draft.value.fallbacks.filter((row) => row.uid !== uid)
}

/* -------------------------------------------------------------- interfaces */

function channelOptionsFor(value: string) {
  const list = channels.value.map((channel) => ({
    value: channel.id,
    label: `${channel.name} (${channel.id})`,
  }))
  if (value && !list.some((option) => option.value === value)) {
    return [...list, { value, label: `${value}（未找到）` }]
  }
  return list
}

function channelName(id: string): string {
  if (!id) return ''
  return channels.value.find((channel) => channel.id === id)?.name ?? id
}

function kindWord(row: DraftInterface): string {
  if (row.kind === 'private') return '私聊'
  if (row.kind === 'group') return '群聊'
  return '标识'
}

function interfaceTitle(row: DraftInterface): string {
  return row.kind === 'custom' ? row.rawKey : row.target
}

function interfaceName(row: DraftInterface): string {
  if (row.kind === 'custom') return ''
  return chatNames.value.get(interfaceKey(row)) ?? ''
}

function removeInterface(uid: string) {
  draft.value.interfaces = draft.value.interfaces.filter((row) => row.uid !== uid)
}

function rowProblem(row: DraftInterface): string {
  if (row.kind === 'custom') return row.rawKey.trim() ? '' : '聊天标识不能为空'
  if (!row.channelId) return '缺少所属频道'
  return row.target.trim() ? '' : '缺少聊天 id'
}

function rowDuplicate(row: DraftInterface): boolean {
  const key = interfaceKey(row)
  if (!key) return false
  return draft.value.interfaces.filter((item) => interfaceKey(item) === key).length > 1
}

interface ChatOption {
  interfaceId: string
  channelId: string
  kind: 'private' | 'group'
  target: string
  lastMessage: string
  timestamp: number
  bound: boolean
  name: string
  owner: string
}

interface ChannelChatGroup {
  id: string
  name: string
  latest: number
  chats: ChatOption[]
}

function otherOwnerOf(key: string): string {
  if (!key) return ''
  for (const agent of agents.value) {
    if (agent.id === activeId.value) continue
    if (Object.prototype.hasOwnProperty.call(agent.boundInterfaces, key)) return agent.id
  }
  return ''
}

const chatNames = computed(() => {
  const names = new Map<string, string>()
  for (const chat of recentChats.value) {
    const name = chat.name?.trim()
    if (name) names.set(chat.interfaceId, name)
  }
  return names
})

const channelGroups = computed<ChannelChatGroup[]>(() => {
  const query = recentQuery.value.trim().toLowerCase()
  const groups = new Map<string, ChannelChatGroup>()
  for (const chat of recentChats.value) {
    const parsed = splitChatKey(chat.chat)
    if (!parsed) continue
    const interfaceId = `chat-${chat.chat}`
    const name = chat.name?.trim() ?? ''
    if (query) {
      const haystack =
        `${parsed.target} ${parsed.channelId} ${channelName(parsed.channelId)} ${name} ${chat.lastMessage}`.toLowerCase()
      if (!haystack.includes(query)) continue
    }
    const owner = otherOwnerOf(interfaceId)
    let group = groups.get(parsed.channelId)
    if (!group) {
      group = { id: parsed.channelId, name: channelName(parsed.channelId), latest: 0, chats: [] }
      groups.set(parsed.channelId, group)
    }
    group.latest = Math.max(group.latest, chat.timestamp)
    group.chats.push({
      interfaceId,
      channelId: parsed.channelId,
      kind: parsed.kind,
      target: parsed.target,
      lastMessage: chat.lastMessage,
      timestamp: chat.timestamp,
      bound: draft.value.interfaces.some((row) => interfaceKey(row) === interfaceId),
      name,
      owner,
    })
  }
  const list = [...groups.values()]
  for (const group of list) group.chats.sort((a, b) => b.timestamp - a.timestamp)
  return list.sort((a, b) => b.latest - a.latest)
})

function togglePicker() {
  pickerOpen.value = !pickerOpen.value
  if (!pickerOpen.value) return
  recentQuery.value = ''
  manualOpen.value = false
  manualError.value = ''
  if (!expandedChannels.value.length && channelGroups.value.length) {
    const first = channelGroups.value[0]
    if (first) expandedChannels.value = [first.id]
  }
}

function toggleChannel(id: string) {
  const list = expandedChannels.value
  expandedChannels.value = list.includes(id) ? list.filter((item) => item !== id) : [...list, id]
}

function isChannelOpen(id: string): boolean {
  if (recentQuery.value.trim()) return true
  return expandedChannels.value.includes(id)
}

function bindRecent(option: ChatOption) {
  if (option.bound || option.owner) return
  if (draft.value.interfaces.some((row) => interfaceKey(row) === option.interfaceId)) return
  draft.value.interfaces.push({
    uid: nextUid(),
    kind: option.kind,
    channelId: option.channelId,
    target: option.target,
    rawKey: '',
    handleMode: option.kind === 'private' ? 'ALWAYS' : 'MENTION',
  })
}

function toggleManual() {
  manualOpen.value = !manualOpen.value
  if (!manualOpen.value) return
  if (!manualChannel.value) manualChannel.value = channels.value[0]?.id ?? ''
  manualError.value = ''
  void nextTick(() => manualInput.value?.focus())
}

function addManual() {
  const channelId = manualChannel.value.trim()
  const target = manualTarget.value.trim()
  if (!channelId) {
    manualError.value = '请选择频道'
    return
  }
  if (!target) {
    manualError.value = '请填写聊天 id'
    return
  }
  if (/[\s:]/.test(target)) {
    manualError.value = '聊天 id 里不能有空格或冒号'
    return
  }
  const key = `chat-${channelId}:${manualKind.value}:${target}`
  if (draft.value.interfaces.some((row) => interfaceKey(row) === key)) {
    manualError.value = '这个聊天已经绑定了'
    return
  }
  const owner = otherOwnerOf(key)
  if (owner) {
    manualError.value = `这个聊天已经归 ${owner} 了`
    return
  }
  draft.value.interfaces.push({
    uid: nextUid(),
    kind: manualKind.value,
    channelId,
    target,
    rawKey: '',
    handleMode: manualKind.value === 'private' ? 'ALWAYS' : 'MENTION',
  })
  manualTarget.value = ''
  manualError.value = ''
  void nextTick(() => manualInput.value?.focus())
}

/* ------------------------------------------------------------------- tools */

function toggleTool(name: string) {
  const index = draft.value.allowedTools.indexOf(name)
  if (index >= 0) draft.value.allowedTools.splice(index, 1)
  else draft.value.allowedTools.push(name)
}

function removeUnknownTool(name: string) {
  draft.value.allowedTools = draft.value.allowedTools.filter((item) => item !== name)
}

function isToolEnabled(name: string): boolean {
  return draft.value.allowedTools.includes(name)
}

function toggleToolDetail(tool: ToolInfo) {
  detailTool.value = detailTool.value?.name === tool.name ? null : tool
}

/* --------------------------------------------------------------- data flow */

function openAgent(id: string) {
  const agent = agents.value.find((item) => item.id === id)
  if (!agent) return
  activeId.value = id
  draft.value = toDraft(agent)
  showBasePrompt.value = false
  detailTool.value = null
  recentQuery.value = ''
  pickerOpen.value = false
  expandedChannels.value = []
  manualOpen.value = false
  manualError.value = ''
  saveError.value = ''
  baseline.value = snapshot()
}

function fallbackToFirst() {
  const first = agents.value[0]
  if (first) {
    openAgent(first.id)
    return
  }
  activeId.value = null
  draft.value = blankDraft()
  showBasePrompt.value = false
  detailTool.value = null
  revealCreate(false)
  baseline.value = snapshot()
}

async function ensureDiscard(): Promise<boolean> {
  if (!dirty.value) return true
  return askConfirm({
    title: '放弃未保存的修改？',
    message: '当前 Agent 的改动还没有保存，离开后会丢失。',
    confirmText: '放弃',
    danger: true,
  })
}

async function switchAgent(id: string) {
  if (busy.value || id === activeId.value) return
  if (!(await ensureDiscard())) return
  openAgent(id)
}

function applyPayload(payload: {
  agents: AgentConfig[]
  tools: ToolInfo[]
  recentChats: RecentChatInfo[]
  baseSystemPrompt: string
}) {
  agents.value = payload.agents
  tools.value = payload.tools
  recentChats.value = payload.recentChats
  baseSystemPrompt.value = payload.baseSystemPrompt
}

async function load(isReload = false) {
  if (isReload) reloading.value = true
  else loading.value = true
  loadError.value = ''
  try {
    if (isReload) {
      const payload = await api.reloadAgents()
      applyPayload(payload)
    } else {
      const [agentPayload, channelPayload, modelPayload] = await Promise.all([
        api.agents(),
        api.channels(),
        api.models(),
      ])
      applyPayload(agentPayload)
      channels.value = channelPayload.channels
      providers.value = modelPayload.providers
    }
    const current = agents.value.find((agent) => agent.id === activeId.value)
    fallbackToFirstSelection(current?.id)
  } catch (error) {
    loadError.value = messageOf(error)
  } finally {
    loading.value = false
    reloading.value = false
  }
}

function fallbackToFirstSelection(currentId?: string) {
  const target = currentId ?? activeId.value
  const agent = agents.value.find((item) => item.id === target) ?? agents.value[0]
  if (agent) {
    openAgent(agent.id)
    return
  }
  activeId.value = null
  draft.value = blankDraft()
  baseline.value = snapshot()
}

function revealCreate(open: boolean) {
  creating.value = open
  newId.value = ''
  createError.value = ''
  if (open) void nextTick(() => createInput.value?.focus())
}

function validateCreate(): string {
  const id = newId.value.trim()
  if (!id) return '请填写 Agent ID'
  if (!/^[A-Za-z0-9_-]+$/.test(id)) return '只能使用字母、数字、短横线和下划线'
  if (id.length > 251) return 'Agent ID 不能超过 251 个字符'
  if (agents.value.some((agent) => agent.id.toLowerCase() === id.toLowerCase()))
    return '这个 ID 已经被使用了'
  if (!modelOptions.value.length) return '请先在模型页面添加至少一个模型'
  return ''
}

async function createAgent() {
  if (busy.value || !creating.value) return
  const problem = validateCreate()
  if (problem) {
    createError.value = problem
    return
  }
  const version = ++createVersion
  saving.value = true
  createError.value = ''
  try {
    const primary = modelOptions.value[0]?.value ?? ''
    const { agent } = await api.createAgent({
      id: newId.value.trim(),
      model: { model: primary, reasoningEffort: null },
      fallbackModels: [],
      boundInterfaces: {},
      identity: '',
      allowedTools: [],
    })
    if (version !== createVersion) return
    agents.value = [...agents.value, agent].sort((a, b) => a.id.localeCompare(b.id))
    creating.value = false
    newId.value = ''
    openAgent(agent.id)
    markSaved('已创建')
  } catch (error) {
    createError.value = messageOf(error)
  } finally {
    saving.value = false
  }
}

async function reloadAgents() {
  if (busy.value) return
  if (!(await ensureDiscard())) return
  await load(true)
}

function validateDraft(): string {
  if (!draft.value.primaryModel.trim()) return '请选择主模型'
  for (const [index, row] of draft.value.fallbacks.entries()) {
    if (!row.model.trim()) return `备选模型 ${index + 1} 还没有选择模型`
  }
  for (const [index, row] of draft.value.interfaces.entries()) {
    const problem = rowProblem(row)
    if (problem) return `第 ${index + 1} 条会话绑定：${problem}`
  }
  for (const [index, row] of draft.value.interfaces.entries()) {
    if (rowDuplicate(row)) return `第 ${index + 1} 条会话绑定和其他条重复了`
  }
  for (const [index, row] of draft.value.interfaces.entries()) {
    const owner = otherOwnerOf(interfaceKey(row))
    if (owner) return `第 ${index + 1} 条：这个聊天已经归 ${owner} 了`
  }
  return ''
}

async function save() {
  const id = activeId.value
  if (!id || !hasDraft.value || busy.value) return
  const problem = validateDraft()
  if (problem) {
    saveError.value = problem
    return
  }
  saving.value = true
  saveError.value = ''
  try {
    const { agent } = await api.updateAgent(id, toPayload())
    agents.value = agents.value.map((item) => (item.id === agent.id ? agent : item))
    baseline.value = snapshot()
    markSaved()
  } catch (error) {
    saveError.value = messageOf(error)
  } finally {
    saving.value = false
  }
}

async function deleteAgent() {
  const agent = active.value
  if (!agent || busy.value) return
  const ok = await askConfirm({
    title: `删除 Agent ${agent.id}？`,
    message: '配置文件会一起删除，正在运行的对话会停止，历史记录仍保留在数据库中。',
    confirmText: '删除',
    danger: true,
  })
  if (!ok) return
  deleting.value = true
  try {
    await api.deleteAgent(agent.id)
    agents.value = agents.value.filter((item) => item.id !== agent.id)
    activeId.value = null
    fallbackToFirst()
  } catch (error) {
    saveError.value = messageOf(error)
  } finally {
    deleting.value = false
  }
}

function handleKeydown(event: KeyboardEvent) {
  if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 's') {
    event.preventDefault()
    if (hasDraft.value && dirty.value && !busy.value) void save()
  }
}

function handleBeforeUnload(event: BeforeUnloadEvent) {
  if (!dirty.value) return
  event.preventDefault()
  event.returnValue = ''
}

onBeforeRouteLeave(async () => {
  if (busy.value) return false
  return ensureDiscard()
})

onMounted(() => {
  window.addEventListener('beforeunload', handleBeforeUnload)
  window.addEventListener('keydown', handleKeydown)
  void load()
})

onBeforeUnmount(() => {
  createVersion++
  window.removeEventListener('beforeunload', handleBeforeUnload)
  window.removeEventListener('keydown', handleKeydown)
  if (savedTimer !== undefined) window.clearTimeout(savedTimer)
  disposePress()
})
</script>

<template>
  <div class="animate-fade-in pb-10 sm:pb-12">
    <Transition name="collapse">
      <div v-if="loadError" class="collapse-body">
        <div class="collapse-clip">
          <div
            class="mt-6 flex items-start gap-2.5 rounded-2xl bg-red-50 px-4 py-3.5 text-red-700"
            role="alert"
          >
            <AlertTriangle :size="16" class="mt-0.5 shrink-0" aria-hidden="true" />
            <div class="min-w-0 flex-1 text-[13px] leading-relaxed">
              <p>{{ loadError }}</p>
              <button
                type="button"
                class="mt-1 font-medium underline decoration-red-300 underline-offset-2 transition hover:decoration-red-500"
                @click="load()"
              >
                重试
              </button>
            </div>
          </div>
        </div>
      </div>
    </Transition>

    <div
      v-if="loading"
      class="mt-6 grid gap-5 lg:grid-cols-[15rem_minmax(0,1fr)]"
      role="status"
      aria-label="正在加载 Agents"
    >
      <div class="h-64 animate-pulse rounded-xl bg-panel"></div>
      <div class="h-96 animate-pulse rounded-xl bg-panel"></div>
    </div>

    <div
      v-else-if="!agents.length && !creating"
      class="mt-6 flex flex-col items-center rounded-2xl bg-panel px-4 py-16 text-center sm:py-20"
    >
      <span class="grid h-12 w-12 place-items-center rounded-2xl bg-white text-brand-600 shadow-sm">
        <Bot :size="22" aria-hidden="true" />
      </span>
      <p class="mt-4 text-[14px] font-medium text-slate-800">还没有 Agent</p>
      <button
        type="button"
        class="press mt-5 inline-flex h-10 items-center gap-1.5 rounded-lg bg-brand-300 px-4 text-[13px] font-medium text-brand-800 hover:bg-brand-350"
        @click="revealCreate(true)"
      >
        <Plus :size="15" :stroke-width="2.4" aria-hidden="true" />
        新建 Agent
      </button>
    </div>

    <div v-else class="mt-6 grid items-start gap-5 lg:grid-cols-[15rem_minmax(0,1fr)] lg:gap-8">
      <aside class="flex min-w-0 flex-col lg:border-r lg:border-hairline lg:pr-4">
        <nav
          aria-label="Agent 列表"
          class="scroll-thin flex min-w-0 gap-1 overflow-x-auto pb-1 lg:flex-col"
        >
          <button
            v-for="agent in agents"
            :key="agent.id"
            type="button"
            :aria-current="agent.id === activeId ? 'true' : undefined"
            :disabled="saving || deleting"
            class="press-tilt inline-flex min-h-11 max-w-64 shrink-0 items-center gap-2 rounded-lg px-3 text-left text-sm disabled:opacity-60 lg:w-full"
            :class="
              agent.id === activeId
                ? 'bg-brand-50 font-medium text-brand-800'
                : 'text-slate-700 hover:bg-panel'
            "
            :style="pressStyle(agent.id)"
            @pointerdown="startPress(agent.id, $event)"
            @pointerup="endPress"
            @pointerleave="endPress"
            @pointercancel="endPress"
            @click="switchAgent(agent.id)"
          >
            <Bot :size="15" class="shrink-0 text-slate-500" aria-hidden="true" />
            <span class="min-w-0 flex-1 truncate" :title="agent.id">{{ agent.id }}</span>
          </button>
          <button
            type="button"
            :disabled="busy"
            class="press ml-3 inline-flex min-h-11 max-w-64 shrink-0 items-center gap-2 rounded-lg px-3 text-sm text-slate-500 hover:bg-panel hover:text-slate-700 disabled:cursor-default disabled:opacity-50 lg:ml-0 lg:mt-3 lg:w-full"
            @click="revealCreate(true)"
          >
            <Plus :size="15" :stroke-width="2.2" aria-hidden="true" />
            新建 Agent
          </button>
        </nav>

        <Transition name="collapse">
          <div v-if="creating" class="collapse-body">
            <div class="collapse-clip">
              <form class="mt-2 rounded-xl bg-panel p-2" @submit.prevent="createAgent">
                <label for="new-agent-id" class="sr-only">Agent ID</label>
                <input
                  id="new-agent-id"
                  ref="createInput"
                  v-model="newId"
                  type="text"
                  spellcheck="false"
                  autocomplete="off"
                  autocapitalize="off"
                  placeholder="agent-id"
                  :aria-invalid="Boolean(createError)"
                  :aria-describedby="createError ? 'new-agent-id-note' : undefined"
                  class="h-9 w-full rounded-lg border border-slate-200 bg-white px-2.5 font-mono text-[12.5px] text-slate-800 outline-none transition duration-150 placeholder:text-slate-300 focus:border-brand-400 focus:ring-4 focus:ring-brand-300/25"
                  @input="createError = ''"
                  @keydown.esc.prevent="revealCreate(false)"
                />
                <p
                  v-if="createError"
                  id="new-agent-id-note"
                  role="alert"
                  class="mt-1.5 text-[11px] leading-relaxed text-red-600"
                >
                  {{ createError }}
                </p>
                <div class="mt-2 flex gap-1.5">
                  <button
                    type="submit"
                    class="press h-9 flex-1 rounded-lg bg-brand-300 text-[12.5px] font-medium text-brand-800 hover:bg-brand-350 disabled:opacity-50"
                    :disabled="saving"
                  >
                    创建
                  </button>
                  <button
                    type="button"
                    class="press h-9 rounded-lg px-2.5 text-[12.5px] text-slate-500 hover:text-slate-700"
                    @click="revealCreate(false)"
                  >
                    取消
                  </button>
                </div>
              </form>
            </div>
          </div>
        </Transition>
      </aside>

      <Transition name="tab" mode="out-in">
        <form
          v-if="hasDraft"
          :key="activeId ?? 'none'"
          class="min-w-0"
          novalidate
          @submit.prevent="save"
        >
          <div class="flex flex-wrap items-center justify-between gap-x-4 gap-y-3">
            <div class="flex min-w-0 items-center gap-2.5">
              <h2 class="truncate text-[20px] font-semibold text-slate-900 sm:text-[22px]">
                {{ activeId }}
              </h2>
              <span
                class="shrink-0 text-[11.5px] text-emerald-600 transition-opacity duration-150"
                :class="showSaved ? 'opacity-100' : 'opacity-0'"
                aria-live="polite"
                :aria-hidden="!showSaved"
              >
                {{ savedNoteText }}
              </span>
            </div>

            <div class="flex w-full flex-wrap items-center gap-1.5 sm:w-auto">
              <button
                type="button"
                class="press flex h-10 items-center gap-1.5 rounded-lg px-2.5 text-[12px] text-red-500 hover:bg-red-50 hover:shadow-[0_1px_2px_rgba(220,38,38,0.06)] disabled:cursor-default disabled:opacity-40 disabled:hover:bg-transparent disabled:hover:shadow-none"
                :disabled="busy"
                title="删除这个 Agent"
                @click="deleteAgent"
              >
                <Trash2 :size="14" aria-hidden="true" />
                删除
              </button>
              <span class="mx-1 hidden h-5 w-px bg-hairline sm:block" aria-hidden="true"></span>
              <button
                type="button"
                class="press grid h-10 w-10 place-items-center rounded-lg text-slate-500 hover:text-slate-800 disabled:cursor-default disabled:opacity-40 disabled:hover:text-slate-500 sm:h-9 sm:w-9"
                :disabled="!dirty || busy"
                aria-label="撤销更改"
                title="撤销更改"
                @click="activeId && openAgent(activeId)"
              >
                <Undo2 :size="15" aria-hidden="true" />
              </button>
              <button
                type="submit"
                class="press flex h-10 min-w-27 items-center justify-center gap-1.5 rounded-lg bg-brand-300 px-3.5 text-[12.5px] font-medium text-brand-800 hover:bg-brand-350 disabled:cursor-default disabled:opacity-40 disabled:hover:bg-brand-300 disabled:hover:text-brand-800"
                :disabled="!dirty || busy"
              >
                <Loader2 v-if="saving" :size="14" class="animate-spin" aria-hidden="true" />
                <Save v-else :size="14" aria-hidden="true" />
                {{ saving ? '保存中' : '保存更改' }}
              </button>
            </div>
          </div>

          <Transition name="collapse">
            <div v-if="saveError" class="collapse-body">
              <div class="collapse-clip">
                <div
                  class="mt-3 flex items-start gap-2.5 rounded-xl bg-red-50 px-4 py-3 text-[12.5px] leading-relaxed text-red-700"
                  role="alert"
                >
                  <AlertTriangle :size="15" class="mt-0.5 shrink-0" aria-hidden="true" />
                  <span class="min-w-0 flex-1">{{ saveError }}</span>
                  <button
                    type="button"
                    class="shrink-0 text-red-500 transition-colors hover:text-red-700"
                    aria-label="关闭提示"
                    @click="saveError = ''"
                  >
                    <X :size="14" aria-hidden="true" />
                  </button>
                </div>
              </div>
            </div>
          </Transition>

          <!-- 绑定聊天 -->
          <section class="mt-6">
            <div class="flex flex-wrap items-center justify-between gap-2">
              <div class="flex items-center gap-2">
                <span class="h-4 w-1 shrink-0 rounded-full bg-brand-400" aria-hidden="true"></span>
                <h3 class="text-[13px] font-semibold text-brand-800">绑定聊天</h3>
              </div>
              <span v-if="draft.interfaces.length" class="text-[11px] text-slate-400"
                >已绑定 {{ draft.interfaces.length }}</span
              >
            </div>

            <div class="mt-2">
              <TransitionGroup name="row" tag="div">
                <div v-for="(row, index) in draft.interfaces" :key="row.uid" class="row-body">
                  <div class="row-clip">
                    <div
                      class="mt-1.5 flex flex-wrap items-center gap-2 rounded-xl border bg-white px-2.5 py-2 transition-colors"
                      :class="
                        rowProblem(row) || rowDuplicate(row) ? 'border-red-200' : 'border-hairline'
                      "
                    >
                      <component
                        :is="
                          row.kind === 'group'
                            ? Users
                            : row.kind === 'custom'
                              ? Link2
                              : MessageCircle
                        "
                        :size="14"
                        class="shrink-0 text-slate-400"
                        aria-hidden="true"
                      />
                      <div class="min-w-0 flex-1">
                        <div class="flex min-w-0 items-baseline gap-1.5">
                          <span class="shrink-0 text-[10.5px] text-slate-400">{{
                            kindWord(row)
                          }}</span>
                          <span
                            class="truncate text-[12px] text-slate-800"
                            :title="interfaceTitle(row)"
                            >{{ interfaceName(row) || interfaceTitle(row) }}</span
                          >
                          <span
                            v-if="interfaceName(row)"
                            class="shrink-0 font-mono text-[10px] text-slate-400"
                            >{{ interfaceTitle(row) }}</span
                          >
                        </div>
                        <p v-if="row.channelId" class="truncate text-[10.5px] text-slate-400">
                          {{ channelName(row.channelId) }}
                        </p>
                      </div>
                      <div
                        v-if="row.kind === 'group'"
                        class="inline-flex rounded-md bg-panel p-0.5"
                        role="group"
                        :aria-label="`第 ${index + 1} 个聊天的回复方式`"
                      >
                        <button
                          type="button"
                          class="press rounded px-2 py-0.5 text-[10.5px] transition-colors"
                          :class="
                            row.handleMode === 'ALWAYS'
                              ? 'bg-white font-medium text-brand-800 shadow-sm'
                              : 'text-slate-500 hover:text-slate-700'
                          "
                          :aria-pressed="row.handleMode === 'ALWAYS'"
                          @click="row.handleMode = 'ALWAYS'"
                        >
                          每条都回
                        </button>
                        <button
                          type="button"
                          class="press rounded px-2 py-0.5 text-[10.5px] transition-colors"
                          :class="
                            row.handleMode === 'MENTION'
                              ? 'bg-white font-medium text-brand-800 shadow-sm'
                              : 'text-slate-500 hover:text-slate-700'
                          "
                          :aria-pressed="row.handleMode === 'MENTION'"
                          @click="row.handleMode = 'MENTION'"
                        >
                          仅 @ 时回
                        </button>
                      </div>
                      <button
                        type="button"
                        class="press grid h-7 w-7 shrink-0 place-items-center rounded-md text-slate-400 hover:text-red-500"
                        :aria-label="`取消绑定第 ${index + 1} 个聊天`"
                        title="取消绑定"
                        @click="removeInterface(row.uid)"
                      >
                        <X :size="14" aria-hidden="true" />
                      </button>
                    </div>
                    <p
                      v-if="rowProblem(row) || rowDuplicate(row)"
                      class="mt-1 px-1 text-[11px] text-red-600"
                    >
                      {{ rowProblem(row) || '这一条和别的重复了' }}
                    </p>
                  </div>
                </div>
              </TransitionGroup>
            </div>

            <div class="mt-3">
              <button
                type="button"
                class="inline-flex h-8 items-center gap-1.5 rounded-lg border border-dashed border-slate-300 px-2.5 text-[11.5px] text-slate-500 transition-colors hover:border-brand-300 hover:text-brand-700"
                :aria-expanded="pickerOpen"
                @click="togglePicker"
              >
                <Plus :size="13" :stroke-width="2.4" aria-hidden="true" />
                添加聊天
                <ChevronDown
                  :size="13"
                  :class="pickerOpen ? 'rotate-180' : ''"
                  class="transition-transform duration-200"
                  aria-hidden="true"
                />
              </button>
            </div>

            <Transition name="collapse">
              <div v-if="pickerOpen" class="collapse-body">
                <div class="collapse-clip">
                  <div class="mt-2 rounded-xl border border-hairline bg-panel p-2">
                    <input
                      v-if="recentChats.length"
                      v-model="recentQuery"
                      type="search"
                      spellcheck="false"
                      autocomplete="off"
                      placeholder="搜索聊天 id、名字或消息"
                      aria-label="搜索聊天"
                      class="h-9 w-full rounded-lg border border-slate-200 bg-white px-3 text-[12px] text-slate-800 outline-none transition duration-150 placeholder:text-slate-300 focus:border-brand-400 focus:ring-4 focus:ring-brand-300/25"
                    />
                    <div class="scroll-thin mt-1 max-h-64 overflow-y-auto">
                      <div v-for="group in channelGroups" :key="group.id">
                        <button
                          type="button"
                          class="flex w-full items-center gap-1.5 rounded-md px-1.5 py-1.5 text-left transition-colors hover:bg-white"
                          :aria-expanded="isChannelOpen(group.id)"
                          @click="toggleChannel(group.id)"
                        >
                          <ChevronDown
                            :size="13"
                            class="shrink-0 text-slate-400 transition-transform duration-200"
                            :class="isChannelOpen(group.id) ? '' : '-rotate-90'"
                            aria-hidden="true"
                          />
                          <span
                            class="min-w-0 flex-1 truncate text-[11.5px] font-medium text-slate-600"
                          >
                            {{ group.name }}
                          </span>
                          <span class="shrink-0 text-[10px] tabular-nums text-slate-400">
                            {{ group.chats.length }}
                          </span>
                        </button>
                        <Transition name="collapse">
                          <div v-if="isChannelOpen(group.id)" class="collapse-body">
                            <div class="collapse-clip">
                              <div class="space-y-0.5 pb-1 pl-5">
                                <button
                                  v-for="option in group.chats"
                                  :key="option.interfaceId"
                                  type="button"
                                  class="group flex w-full items-center gap-2 rounded-md px-1.5 py-1.5 text-left transition-colors hover:bg-white disabled:cursor-default disabled:hover:bg-transparent"
                                  :aria-label="`绑定聊天 ${option.target}`"
                                  :class="option.owner ? 'opacity-60' : ''"
                                  :disabled="option.bound || !!option.owner"
                                  @click="bindRecent(option)"
                                >
                                  <component
                                    :is="option.kind === 'group' ? Users : MessageCircle"
                                    :size="14"
                                    class="shrink-0 text-slate-400"
                                    aria-hidden="true"
                                  />
                                  <div class="min-w-0 flex-1">
                                    <div class="flex min-w-0 items-baseline gap-1.5">
                                      <span class="shrink-0 text-[10.5px] text-slate-400">
                                        {{ option.kind === 'private' ? '私聊' : '群聊' }}
                                      </span>
                                      <span class="truncate text-[11.5px] text-slate-700">
                                        {{ option.name || option.target }}
                                      </span>
                                      <span
                                        v-if="option.name"
                                        class="shrink-0 font-mono text-[10px] text-slate-400"
                                      >
                                        {{ option.target }}
                                      </span>
                                    </div>
                                    <p class="truncate text-[11px] text-slate-500">
                                      {{ option.lastMessage }}
                                    </p>
                                  </div>
                                  <span
                                    v-if="option.bound"
                                    class="inline-flex shrink-0 items-center gap-0.5 text-[10px] text-emerald-600"
                                  >
                                    <Check :size="12" aria-hidden="true" />
                                    已绑定
                                  </span>
                                  <span
                                    v-else-if="option.owner"
                                    class="shrink-0 text-[10px] text-slate-400"
                                  >
                                    已绑定 {{ option.owner }}
                                  </span>
                                  <span
                                    v-else
                                    class="grid h-7 w-7 shrink-0 place-items-center rounded-md text-slate-300 transition-colors group-hover:text-brand-600"
                                    aria-hidden="true"
                                  >
                                    <Plus :size="14" :stroke-width="2.4" />
                                  </span>
                                </button>
                              </div>
                            </div>
                          </div>
                        </Transition>
                      </div>
                      <p
                        v-if="!channelGroups.length"
                        class="px-2 py-6 text-center text-[11.5px] text-slate-400"
                      >
                        {{ recentQuery.trim() ? '没有匹配的聊天' : '还没有收到过消息' }}
                      </p>
                    </div>

                    <div class="mt-2 border-t border-hairline pt-2">
                      <button
                        type="button"
                        class="flex items-center gap-1 text-[11.5px] text-slate-500 transition-colors hover:text-brand-700"
                        :aria-expanded="manualOpen"
                        @click="toggleManual"
                      >
                        手动填写聊天 id
                        <ChevronDown
                          :size="13"
                          :class="manualOpen ? 'rotate-180' : ''"
                          class="transition-transform duration-200"
                          aria-hidden="true"
                        />
                      </button>
                      <Transition name="collapse">
                        <div v-if="manualOpen" class="collapse-body">
                          <div class="collapse-clip">
                            <div class="mt-2 rounded-lg border border-hairline bg-white p-2.5">
                              <div class="flex flex-wrap items-end gap-2">
                                <div class="min-w-0 flex-1">
                                  <span class="mb-1 block text-[11px] text-slate-500">频道</span>
                                  <SelectField
                                    :model-value="manualChannel"
                                    :options="channelOptionsFor(manualChannel)"
                                    label="聊天所属频道"
                                    placeholder="选择一个频道"
                                    @update:model-value="manualChannel = $event"
                                  />
                                </div>
                                <div
                                  class="inline-flex rounded-lg bg-panel p-0.5"
                                  role="group"
                                  aria-label="聊天类型"
                                >
                                  <button
                                    v-for="option in kindOptions"
                                    :key="option.value"
                                    type="button"
                                    class="press rounded-md px-2.5 py-1 text-[11.5px] transition-colors"
                                    :class="
                                      manualKind === option.value
                                        ? 'bg-white font-medium text-brand-800 shadow-sm'
                                        : 'text-slate-500 hover:text-slate-700'
                                    "
                                    :aria-pressed="manualKind === option.value"
                                    @click="manualKind = option.value"
                                  >
                                    {{ option.label }}
                                  </button>
                                </div>
                              </div>
                              <div class="mt-2 flex gap-2">
                                <div class="min-w-0 flex-1">
                                  <label for="manual-target" class="sr-only">聊天 id</label>
                                  <input
                                    id="manual-target"
                                    ref="manualInput"
                                    v-model="manualTarget"
                                    type="text"
                                    inputmode="numeric"
                                    spellcheck="false"
                                    autocomplete="off"
                                    placeholder="聊天 id，例如 123456789"
                                    class="h-10 w-full rounded-lg border border-slate-200 bg-white px-3 font-mono text-[12.5px] text-slate-800 outline-none transition duration-150 placeholder:font-sans placeholder:text-slate-300 focus:border-brand-400 focus:ring-4 focus:ring-brand-300/25 sm:h-9"
                                    @input="manualError = ''"
                                    @keydown.enter.prevent="addManual"
                                  />
                                </div>
                                <button
                                  type="button"
                                  class="press h-10 shrink-0 rounded-lg bg-brand-300 px-3.5 text-[12px] font-medium text-brand-800 hover:bg-brand-350 sm:h-9"
                                  @click="addManual"
                                >
                                  绑定
                                </button>
                              </div>
                              <p
                                v-if="manualError"
                                class="mt-1.5 text-[11px] text-red-600"
                                role="alert"
                              >
                                {{ manualError }}
                              </p>
                            </div>
                          </div>
                        </div>
                      </Transition>
                    </div>
                  </div>
                </div>
              </div>
            </Transition>
          </section>

          <!-- 模型 -->
          <section class="mt-6">
            <div class="flex items-center gap-2">
              <span class="h-4 w-1 shrink-0 rounded-full bg-brand-400" aria-hidden="true"></span>
              <h3 class="text-[13px] font-semibold text-brand-800">模型</h3>
            </div>
            <div class="mt-3 rounded-xl border border-brand-200 bg-brand-50 p-3 sm:p-3.5">
              <div class="flex items-center gap-2">
                <span
                  class="rounded-md bg-white px-2 py-0.5 text-[10.5px] font-medium text-brand-700 ring-1 ring-brand-200"
                  >主模型</span
                >
              </div>
              <div class="mt-2 grid gap-2 sm:grid-cols-[minmax(0,1fr)_9.5rem]">
                <div>
                  <span class="mb-1 block text-[11px] text-slate-500">选择模型</span>
                  <SelectField
                    :model-value="draft.primaryModel"
                    :options="modelOptionsFor(draft.primaryModel)"
                    label="主模型"
                    :placeholder="modelOptions.length ? '选择一个模型' : '没有可用模型'"
                    @update:model-value="setPrimaryModel"
                  />
                </div>
                <div v-if="effortsFor(draft.primaryModel).length">
                  <span class="mb-1 block text-[11px] text-slate-500">思考强度</span>
                  <SelectField
                    :model-value="draft.primaryEffort"
                    :options="[
                      { value: '', label: '默认' },
                      ...effortsFor(draft.primaryModel).map((effort) => ({
                        value: effort,
                        label: effort,
                      })),
                    ]"
                    label="主模型的思考强度"
                    @update:model-value="draft.primaryEffort = $event"
                  />
                </div>
              </div>
              <p
                v-if="modelMeta(draft.primaryModel).length"
                class="mt-2 flex flex-wrap gap-x-3 gap-y-1 text-[10.5px] text-slate-500"
              >
                <span v-for="meta in modelMeta(draft.primaryModel)" :key="meta">{{ meta }}</span>
              </p>
            </div>

            <TransitionGroup name="row" tag="div">
              <div v-for="(row, index) in draft.fallbacks" :key="row.uid" class="row-body">
                <div class="row-clip">
                  <div
                    class="mt-2 rounded-xl border border-hairline bg-white p-3 shadow-[0_1px_2px_rgba(15,23,42,0.05)] sm:p-3.5"
                  >
                    <div class="flex items-center gap-2">
                      <span class="rounded-md bg-panel px-2 py-0.5 text-[10.5px] text-slate-500"
                        >备选 {{ index + 1 }}</span
                      >
                      <div class="ml-auto flex items-center gap-0.5">
                        <button
                          type="button"
                          class="press grid h-8 w-8 place-items-center rounded-md text-slate-400 hover:text-slate-700 disabled:opacity-30 disabled:hover:text-slate-400"
                          :disabled="index === 0"
                          aria-label="上移"
                          title="上移"
                          @click="moveFallback(index, -1)"
                        >
                          <ChevronUp :size="14" aria-hidden="true" />
                        </button>
                        <button
                          type="button"
                          class="press grid h-8 w-8 place-items-center rounded-md text-slate-400 hover:text-slate-700 disabled:opacity-30 disabled:hover:text-slate-400"
                          :disabled="index === draft.fallbacks.length - 1"
                          aria-label="下移"
                          title="下移"
                          @click="moveFallback(index, 1)"
                        >
                          <ChevronDown :size="14" aria-hidden="true" />
                        </button>
                        <button
                          type="button"
                          class="press grid h-8 w-8 place-items-center rounded-md text-slate-400 hover:text-red-500"
                          aria-label="删除这个备选模型"
                          title="删除"
                          @click="removeFallback(row.uid)"
                        >
                          <X :size="14" aria-hidden="true" />
                        </button>
                      </div>
                    </div>
                    <div class="mt-2 grid gap-2 sm:grid-cols-[minmax(0,1fr)_9.5rem]">
                      <div>
                        <span class="mb-1 block text-[11px] text-slate-500">选择模型</span>
                        <SelectField
                          :model-value="row.model"
                          :options="modelOptionsFor(row.model)"
                          :label="`备选模型 ${index + 1}`"
                          :placeholder="modelOptions.length ? '选择一个模型' : '没有可用模型'"
                          @update:model-value="setFallbackModel(row, $event)"
                        />
                      </div>
                      <div v-if="effortsFor(row.model).length">
                        <span class="mb-1 block text-[11px] text-slate-500">思考强度</span>
                        <SelectField
                          :model-value="row.reasoningEffort"
                          :options="[
                            { value: '', label: '默认' },
                            ...effortsFor(row.model).map((effort) => ({
                              value: effort,
                              label: effort,
                            })),
                          ]"
                          :label="`备选模型 ${index + 1} 的思考强度`"
                          @update:model-value="row.reasoningEffort = $event"
                        />
                      </div>
                    </div>
                  </div>
                </div>
              </div>
            </TransitionGroup>

            <button
              type="button"
              class="mt-2 flex items-center gap-1.5 rounded-lg px-1 py-1.5 text-[12px] text-slate-500 transition-colors hover:text-brand-700 disabled:cursor-default disabled:opacity-40"
              :disabled="!modelOptions.length"
              @click="addFallback"
            >
              <Plus :size="13" :stroke-width="2.4" aria-hidden="true" />
              添加备选模型
            </button>
          </section>

          <!-- 人设 -->
          <section class="mt-6">
            <div class="flex flex-wrap items-center justify-between gap-2">
              <div class="flex items-center gap-2">
                <span class="h-4 w-1 shrink-0 rounded-full bg-brand-400" aria-hidden="true"></span>
                <h3 class="text-[13px] font-semibold text-brand-800">人设</h3>
              </div>
              <button
                type="button"
                class="flex items-center gap-1 text-[11.5px] text-slate-500 transition-colors hover:text-brand-700"
                :aria-expanded="showBasePrompt"
                @click="showBasePrompt = !showBasePrompt"
              >
                查看内置基础提示词
                <ChevronDown
                  :size="13"
                  class="transition-transform duration-200"
                  :class="showBasePrompt ? 'rotate-180' : ''"
                  aria-hidden="true"
                />
              </button>
            </div>

            <Transition name="collapse">
              <div v-if="showBasePrompt" class="collapse-body">
                <div class="collapse-clip">
                  <div class="mt-2.5 overflow-hidden rounded-xl border border-hairline bg-panel">
                    <div
                      class="flex items-center justify-between gap-2 border-b border-hairline px-3.5 py-1.5"
                    >
                      <span class="text-[10.5px] font-medium text-slate-500">基础提示词</span>
                      <span class="text-[10px] text-slate-400">只读</span>
                    </div>
                    <div class="scroll-thin max-h-52 overflow-y-auto px-3.5 py-3">
                      <pre
                        class="whitespace-pre-wrap font-mono text-[11px] leading-relaxed text-slate-500"
                        >{{ baseSystemPrompt }}</pre>
                    </div>
                  </div>
                </div>
              </div>
            </Transition>

            <label for="agent-identity" class="sr-only">人设描述</label>
            <textarea
              id="agent-identity"
              v-model="draft.identity"
              rows="7"
              spellcheck="false"
              placeholder="例如：你是一个安静的日常助手，说话简短，会主动提醒日程，遇到不确定的事先问一句。"
              class="field-sizing-content mt-3 min-h-40 w-full resize-y rounded-xl border border-slate-200 bg-white px-3.5 py-3 text-[13px] leading-relaxed text-slate-800 outline-none transition duration-150 placeholder:text-slate-300 focus:border-brand-400 focus:ring-4 focus:ring-brand-300/25"
            ></textarea>
            <p class="mt-1.5 text-right text-[10.5px] tabular-nums text-slate-400">
              {{ draft.identity.length }} 字
            </p>
          </section>

          <!-- 技能 -->
          <section class="mt-6">
            <div class="flex flex-wrap items-center justify-between gap-2">
              <div class="flex items-center gap-2">
                <span class="h-4 w-1 shrink-0 rounded-full bg-brand-400" aria-hidden="true"></span>
                <h3 class="text-[13px] font-semibold text-brand-800">技能</h3>
              </div>
              <span class="text-[11px] text-slate-400"
                >已启用 {{ draft.allowedTools.length }} / {{ tools.length }}</span
              >
            </div>

            <div
              v-if="!tools.length"
              class="mt-3 rounded-xl bg-white px-3.5 py-6 text-center text-[12px] text-slate-400"
            >
              目前没有注册任何工具
            </div>

            <div v-else class="mt-3 grid gap-2 sm:grid-cols-2 xl:grid-cols-3">
              <div
                v-for="tool in tools"
                :key="tool.name"
                class="group flex items-center gap-1 rounded-xl border p-1.5 pr-1 transition-[background-color,border-color,box-shadow] duration-150"
                :class="
                  isToolEnabled(tool.name)
                    ? 'border-brand-300 bg-brand-50 shadow-[0_1px_2px_rgba(43,70,97,0.06)]'
                    : 'border-hairline bg-white hover:border-brand-200 hover:shadow-[0_1px_2px_rgba(15,23,42,0.04)]'
                "
              >
                <button
                  type="button"
                  class="flex min-w-0 flex-1 items-center gap-2 rounded-lg px-1.5 py-1.5 text-left"
                  :aria-pressed="isToolEnabled(tool.name)"
                  :aria-label="`${isToolEnabled(tool.name) ? '停用' : '启用'}工具 ${tool.name}`"
                  @click="toggleTool(tool.name)"
                >
                  <span
                    class="grid h-7 w-7 shrink-0 place-items-center rounded-lg transition-colors"
                    :class="
                      isToolEnabled(tool.name)
                        ? 'bg-white text-brand-600 group-hover:text-brand-700'
                        : 'bg-panel text-slate-400 group-hover:text-brand-500'
                    "
                    aria-hidden="true"
                  >
                    <Wrench :size="13" />
                  </span>
                  <span
                    class="min-w-0 flex-1 truncate font-mono text-[12.5px]"
                    :class="isToolEnabled(tool.name) ? 'text-brand-800' : 'text-slate-800'"
                  >
                    {{ tool.name }}
                  </span>
                  <span
                    class="grid h-5 w-5 shrink-0 place-items-center rounded-full border transition-colors"
                    :class="
                      isToolEnabled(tool.name)
                        ? 'border-brand-400 bg-brand-400 text-white'
                        : 'border-slate-200 text-transparent'
                    "
                    aria-hidden="true"
                  >
                    <Check :size="11" :stroke-width="3" />
                  </span>
                </button>
                <button
                  type="button"
                  class="press grid h-7 w-7 shrink-0 place-items-center rounded-md"
                  :class="
                    detailTool?.name === tool.name
                      ? 'text-brand-600'
                      : 'text-slate-300 hover:text-slate-600'
                  "
                  :aria-expanded="detailTool?.name === tool.name"
                  :aria-label="`${tool.name} 的工具详情`"
                  title="工具详情"
                  @click="toggleToolDetail(tool)"
                >
                  <Info :size="13" aria-hidden="true" />
                </button>
              </div>
            </div>

            <Transition name="collapse">
              <div v-if="detailTool" class="collapse-body">
                <div class="collapse-clip">
                  <div
                    class="mt-2 rounded-xl border border-hairline bg-white p-3 shadow-[0_1px_2px_rgba(15,23,42,0.05)] sm:p-3.5"
                  >
                    <div class="flex items-start justify-between gap-2">
                      <p class="font-mono text-[12px] text-slate-800">{{ detailTool.name }}</p>
                      <button
                        type="button"
                        class="text-slate-400 transition-colors hover:text-slate-600"
                        aria-label="收起工具详情"
                        @click="detailTool = null"
                      >
                        <X :size="14" aria-hidden="true" />
                      </button>
                    </div>
                    <p
                      class="mt-2 whitespace-pre-wrap text-[11.5px] leading-relaxed text-slate-500"
                    >
                      {{ detailTool.description }}
                    </p>
                    <ul v-if="detailTool.parameters.length" class="mt-2 space-y-1.5">
                      <li
                        v-for="param in detailTool.parameters"
                        :key="param.name"
                        class="text-[11.5px] leading-relaxed text-slate-500"
                      >
                        <span class="font-mono text-slate-700">{{ param.name }}</span>
                        <span
                          class="ml-1.5 rounded bg-panel px-1.5 py-0.5 text-[10px] text-slate-500"
                          >{{ param.type }}</span
                        >
                        <span v-if="param.required" class="ml-1 text-[10px] text-red-500"
                          >必填</span
                        >
                        <span class="mt-0.5 block">{{ param.description }}</span>
                      </li>
                    </ul>
                  </div>
                </div>
              </div>
            </Transition>

            <div v-if="unknownTools.length" class="mt-3 flex flex-wrap items-center gap-1.5">
              <span
                v-for="name in unknownTools"
                :key="name"
                class="inline-flex items-center gap-1.5 rounded-md border border-dashed border-slate-200 bg-white px-2 py-1 font-mono text-[11px] text-slate-400"
                title="当前程序没有注册这个工具"
              >
                {{ name }}
                <span class="text-[10px] text-slate-300">未注册</span>
                <button
                  type="button"
                  class="text-slate-300 transition-colors hover:text-red-500"
                  :aria-label="`移除未注册的工具 ${name}`"
                  @click="removeUnknownTool(name)"
                >
                  <X :size="11" aria-hidden="true" />
                </button>
              </span>
            </div>
          </section>
        </form>
      </Transition>
    </div>

    <ConfirmDialog
      :open="!!confirmState"
      :title="confirmState?.title ?? ''"
      :message="confirmState?.message"
      :confirm-text="confirmState?.confirmText"
      :danger="confirmState?.danger"
      @confirm="answerConfirm(true)"
      @cancel="answerConfirm(false)"
    />
  </div>
</template>

<style scoped>
/*
 * 展开/收起都按真实高度做动画，下面的内容跟着一起位移，
 * 不会出现只有面板在渐变、周围元素瞬间跳一下的情况。
 */
.collapse-body,
.row-body {
  display: grid;
  grid-template-rows: 1fr;
}

.collapse-body > .collapse-clip,
.row-body > .row-clip {
  min-height: 0;
}

.collapse-enter-active,
.collapse-leave-active {
  overflow: hidden;
  transition:
    grid-template-rows 220ms cubic-bezier(0.22, 1, 0.36, 1),
    opacity 160ms ease;
}

.collapse-enter-active > .collapse-clip,
.collapse-leave-active > .collapse-clip {
  overflow: hidden;
}

.collapse-enter-from,
.collapse-leave-to {
  grid-template-rows: 0fr;
  opacity: 0;
}

.row-enter-active,
.row-leave-active {
  overflow: hidden;
  transition:
    grid-template-rows 200ms cubic-bezier(0.22, 1, 0.36, 1),
    opacity 160ms ease;
}

.row-enter-active > .row-clip,
.row-leave-active > .row-clip {
  overflow: hidden;
}

.row-enter-from,
.row-leave-to {
  grid-template-rows: 0fr;
  opacity: 0;
}

.row-move {
  transition: transform 200ms cubic-bezier(0.22, 1, 0.36, 1);
}

@media (prefers-reduced-motion: reduce) {
  .collapse-enter-active,
  .collapse-leave-active,
  .row-enter-active,
  .row-leave-active,
  .row-move {
    transition: none;
  }
}
</style>

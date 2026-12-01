<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowLeft, BookOpen, CheckCircle2, EyeOff, FileQuestion, Search, SlidersHorizontal, XCircle } from '@lucide/vue'
import { useRoute } from 'vue-router'
import { coreApi, CoreApiError } from '../services/core'
import { useConfigStore } from '../stores/config'
import type { KnowledgeDomain, KnowledgeTopicNode, QuestionDetail, QuestionSummary } from '../types/api'

const PAGE_SIZE = 50
// Matches the single-column breakpoint in base.css, where the detail becomes a full-screen sheet.
const NARROW_QUERY = '(max-width: 1180px)'

const config = useConfigStore()
const route = useRoute()
const domains = ref<KnowledgeDomain[]>([])
const domainError = ref('')
const items = ref<QuestionSummary[]>([])
const total = ref(0)
const nextCursor = ref<string | null>(null)
const selected = ref<QuestionDetail | null>(null)
const loading = ref(false)
const loadingMore = ref(false)
const error = ref('')
const query = ref('')
const domainId = ref(typeof route.query.domainId === 'string' ? route.query.domainId : '')
const topicId = ref(typeof route.query.topicId === 'string' ? route.query.topicId : '')
const type = ref('')
const learningState = ref(typeof route.query.learningState === 'string' ? route.query.learningState : 'learned')
const result = ref('')
const questionStatus = ref('active')
const maintaining = ref(false)
const confirmingDelete = ref(false)
const deletionReason = ref('不再需要训练这道题')
const notice = ref('')
const topicTree = ref<KnowledgeTopicNode[]>([])
const filtersOpen = ref(false)
let timer: number | undefined
// Only the latest list request may update the page; older responses are aborted and ignored.
let requestSeq = 0
let inFlight: AbortController | undefined
const detailPanel = ref<HTMLElement | null>(null)
const narrowLayout = ref(false)
let narrowMedia: MediaQueryList | undefined
const sheetOpen = computed(() => narrowLayout.value && selected.value !== null)

function syncNarrowLayout() { narrowLayout.value = narrowMedia?.matches ?? false }

// Each open/close bumps this so a slow detail response cannot reopen a closed or replaced question.
let detailSeq = 0

function closeDetail() {
  detailSeq++
  selected.value = null
  confirmingDelete.value = false
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape' && sheetOpen.value) closeDetail()
}

// Topics with questions in the chosen domain, indented by depth for the knowledge-point picker.
const topicOptions = computed(() => {
  const options: { id: string; label: string }[] = []
  const walk = (nodes: KnowledgeTopicNode[], depth: number) => {
    for (const node of nodes) {
      if (!node.activeQuestionCount) continue
      options.push({ id: node.id, label: `${'　'.repeat(depth)}${node.name}（${node.activeQuestionCount}）` })
      walk(node.children, depth + 1)
    }
  }
  walk(topicTree.value, 0)
  return options
})
const topicOutsideTree = computed(() => !!topicId.value && !topicOptions.value.some(option => option.id === topicId.value))
const activeFilterCount = computed(() => [
  questionStatus.value !== 'active', !!domainId.value, !!topicId.value, !!type.value,
  learningState.value !== 'learned', !!result.value,
].filter(Boolean).length)

async function loadTopicTree() {
  const id = domainId.value
  if (!id) { topicTree.value = []; return }
  try {
    const tree = await coreApi.knowledgeCatalogTree(id)
    if (id === domainId.value) topicTree.value = tree.roots
  } catch {
    if (id === domainId.value) topicTree.value = []
  }
}

const listTitle = computed(() => learningState.value === 'all' ? '全部题目' : learningState.value === 'unseen' ? '未学习题目' : '已学习题目')
const emptyCopy = computed(() => `没有符合条件的${listTitle.value}`)

function currentFilters(): Record<string, string> {
  const filters: Record<string, string> = { learningState: learningState.value, limit: String(PAGE_SIZE), status: questionStatus.value }
  if (query.value.trim()) filters.q = query.value.trim()
  if (domainId.value) filters.domainId = domainId.value
  if (topicId.value.trim()) filters.topicId = topicId.value.trim()
  if (type.value) filters.type = type.value
  if (result.value) filters.result = result.value
  return filters
}

async function load(append = false) {
  if (!config.configured || (append && !nextCursor.value)) return
  inFlight?.abort()
  const controller = new AbortController()
  inFlight = controller
  const seq = ++requestSeq
  const filters = currentFilters()
  if (append && nextCursor.value) filters.cursor = nextCursor.value
  if (append) loadingMore.value = true
  else loading.value = true
  error.value = ''
  try {
    const page = await coreApi.questions(filters, controller.signal)
    if (seq !== requestSeq) return
    if (append) {
      const known = new Set(items.value.map(item => item.id))
      items.value = [...items.value, ...page.items.filter(item => !known.has(item.id))]
    } else {
      items.value = page.items
      if (selected.value && !items.value.some(item => item.id === selected.value?.summary.id)) selected.value = null
    }
    total.value = page.total
    nextCursor.value = page.nextCursor
  } catch (cause) {
    if (seq !== requestSeq) return
    error.value = cause instanceof CoreApiError ? cause.message : '题库读取失败'
  } finally {
    if (seq === requestSeq) {
      loading.value = false
      loadingMore.value = false
      inFlight = undefined
    }
  }
}

async function loadDomains() {
  domainError.value = ''
  try {
    domains.value = await coreApi.knowledgeDomains()
  } catch (cause) {
    domains.value = []
    domainError.value = `领域列表读取失败：${cause instanceof Error ? cause.message : '未知错误'}`
  }
}

async function openQuestion(id: string) {
  confirmingDelete.value = false
  error.value = ''
  const seq = ++detailSeq
  try {
    const detail = await coreApi.question(id)
    if (seq !== detailSeq) return
    selected.value = detail
    await nextTick()
    // Show each newly opened question from its top, whether in the sticky panel or the mobile sheet.
    if (detailPanel.value) detailPanel.value.scrollTop = 0
    if (sheetOpen.value) detailPanel.value?.focus()
  } catch (cause) {
    if (seq === detailSeq) error.value = cause instanceof CoreApiError ? cause.message : '题目详情读取失败'
  }
}

async function maintainQuestion(remove: boolean) {
  if (!selected.value || maintaining.value || (remove && !deletionReason.value.trim())) return
  const { id, version } = selected.value.summary
  maintaining.value = true
  error.value = ''
  notice.value = ''
  try {
    if (remove) await coreApi.deleteQuestion(id, version, deletionReason.value.trim())
    else await coreApi.restoreQuestion(id, version)
    confirmingDelete.value = false
    await load()
    notice.value = remove ? '题目已移出题库和训练，历史答题记录保留。' : '题目已恢复，将按原复习进度参与训练。'
  } catch (cause) {
    error.value = cause instanceof CoreApiError ? cause.message : '题目操作失败'
    if (cause instanceof CoreApiError && cause.code === 'question_version_conflict') {
      selected.value = await coreApi.question(id).catch(() => selected.value)
      confirmingDelete.value = false
      error.value = '题目版本已更新，请查看最新内容后重新操作。'
    }
  } finally { maintaining.value = false }
}

function formatDate(value: string | null) {
  return value ? new Intl.DateTimeFormat('zh-CN', { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' }).format(new Date(value)) : '—'
}

watch(domainId, (next, previous) => {
  // A topic belongs to one domain; switching domains clears it (an initial ?topicId= link is kept).
  if (previous !== undefined && next !== previous) topicId.value = ''
  void loadTopicTree()
})
watch([domainId, topicId, type, learningState, result, questionStatus], () => {
  confirmingDelete.value = false
  void load()
})
// Keep the page behind the mobile detail sheet from scrolling.
watch(sheetOpen, (open) => { document.documentElement.classList.toggle('sheet-open', open) })
watch(query, () => { window.clearTimeout(timer); timer = window.setTimeout(() => void load(), 180) })
onMounted(async () => {
  narrowMedia = window.matchMedia?.(NARROW_QUERY)
  syncNarrowLayout()
  narrowMedia?.addEventListener?.('change', syncNarrowLayout)
  window.addEventListener('keydown', onKeydown)
  if (!config.configured) return
  await Promise.all([loadDomains(), load(), loadTopicTree()])
})
onBeforeUnmount(() => {
  narrowMedia?.removeEventListener?.('change', syncNarrowLayout)
  window.removeEventListener('keydown', onKeydown)
  document.documentElement.classList.remove('sheet-open')
  window.clearTimeout(timer)
  inFlight?.abort()
})
</script>

<template>
  <main class="question-bank-page page-container">
    <header class="catalog-heading">
      <div><h1>题库</h1><p>浏览、删除或恢复题目；内容修改通过 Codex 完成，未学习题目不会提前显示答案。</p></div>
    </header>
    <section v-if="!config.configured" class="catalog-empty content-card">
      <FileQuestion :size="42" /><h2>先连接你的私人实例</h2><p>题库始终需要 Bootstrap Token，即使实例开放了匿名统计看板。</p>
      <RouterLink class="button primary" to="/settings">配置实例</RouterLink>
    </section>
    <template v-else>
      <section class="question-filters content-card" :class="{ open: filtersOpen }">
        <div class="question-filter-search">
          <label class="catalog-search"><Search :size="16" /><input v-model="query" placeholder="搜索题目标题或题干" aria-label="搜索题目" /></label>
          <button type="button" class="button ghost question-filter-toggle" :aria-expanded="filtersOpen" @click="filtersOpen = !filtersOpen">
            <SlidersHorizontal :size="16" />筛选<span v-if="activeFilterCount" class="filter-count">{{ activeFilterCount }}</span>
          </button>
        </div>
        <label class="filter-field"><span>领域</span>
          <select v-model="domainId"><option value="">全部领域</option><option v-for="domain in domains" :key="domain.id" :value="domain.id">{{ domain.name }}</option></select>
        </label>
        <label class="filter-field"><span>知识点</span>
          <select v-model="topicId" :disabled="!domainId && !topicId">
            <option value="">{{ domainId ? '全部知识点' : '先选择领域' }}</option>
            <option v-if="topicOutsideTree" :value="topicId">{{ topicId }}</option>
            <option v-for="option in topicOptions" :key="option.id" :value="option.id">{{ option.label }}</option>
          </select>
        </label>
        <label class="filter-field"><span>题型</span>
          <select v-model="type"><option value="">全部题型</option><option value="single_choice">单选题</option><option value="multiple_choice">多选题</option></select>
        </label>
        <label class="filter-field"><span>学习状态</span>
          <select v-model="learningState"><option value="all">全部</option><option value="learned">已学习</option><option value="unseen">未学习</option></select>
        </label>
        <label class="filter-field"><span>最近结果</span>
          <select v-model="result" :disabled="learningState === 'unseen'"><option value="">不限</option><option value="correct">最近答对</option><option value="wrong">最近答错</option></select>
        </label>
        <label class="filter-field"><span>题目状态</span>
          <select v-model="questionStatus" aria-label="题目状态"><option value="active">正常</option><option value="deleted">已删除</option></select>
        </label>
      </section>
      <p v-if="domainError" class="error-banner" role="alert">{{ domainError }}</p>
      <p v-if="error" class="error-banner" role="alert">{{ error }}</p>
      <p v-if="notice" role="status">{{ notice }}</p>
      <section class="question-bank-workspace">
        <div class="question-list content-card">
          <div class="catalog-panel-title"><FileQuestion :size="18" /><strong>{{ listTitle }}</strong><span class="catalog-count" :title="`已显示 ${items.length} / ${total}`">{{ total }}</span></div>
          <p v-if="loading" class="catalog-no-result">正在读取题库…</p>
          <p v-else-if="!items.length" class="catalog-no-result">{{ emptyCopy }}</p>
          <template v-else>
            <button v-for="item in items" :key="item.id" type="button" class="question-row" :class="{ active: selected?.summary.id === item.id }" @click="openQuestion(item.id)">
              <span><strong>{{ item.title }}</strong><em>{{ item.stem }}</em></span>
              <small>{{ item.type === 'multiple_choice' ? '多选' : '单选' }} · 难度 {{ item.difficulty }} · {{ item.attemptCount }} 次作答</small>
            </button>
            <button v-if="nextCursor" type="button" class="button secondary question-load-more" :disabled="loadingMore" @click="load(true)">
              {{ loadingMore ? '正在加载…' : `加载更多（已显示 ${items.length} / ${total}）` }}
            </button>
          </template>
        </div>
        <aside
          ref="detailPanel"
          class="question-detail content-card"
          :class="{ open: selected }"
          :role="sheetOpen ? 'dialog' : undefined"
          :aria-modal="sheetOpen ? 'true' : undefined"
          :aria-label="sheetOpen ? '题目详情' : undefined"
          tabindex="-1"
        >
          <template v-if="selected">
            <button type="button" class="button ghost question-detail-close" @click="closeDetail"><ArrowLeft :size="16" />返回列表</button>
            <div class="topic-section">
              <p v-if="selected.summary.status === 'deleted'">已删除 · {{ formatDate(selected.summary.deletedAt) }} · {{ selected.summary.deletionReason }}</p>
              <button v-if="selected.summary.status === 'deleted'" class="button secondary" :disabled="maintaining" @click="maintainQuestion(false)">恢复题目</button>
              <button v-else class="button secondary" :disabled="maintaining" @click="confirmingDelete = true">删除题目</button>
              <div v-if="confirmingDelete" class="question-delete-confirm" role="group" aria-label="确认删除题目">
                <p>删除后退出训练，保留历史答题记录。正在等待回答的该题会被取消，可以随时恢复题目。</p>
                <label>删除原因<input v-model="deletionReason" :disabled="maintaining" /></label>
                <div><button class="button secondary" :disabled="maintaining" @click="confirmingDelete = false">取消</button><button class="button primary" :disabled="maintaining || !deletionReason.trim()" @click="maintainQuestion(true)">确认删除</button></div>
              </div>
            </div>
            <p class="card-kicker">题目详情 · V{{ selected.summary.version }}</p><h2>{{ selected.summary.title }}</h2><p>{{ selected.summary.stem }}</p>
            <ol class="question-detail-options"><li v-for="option in selected.question.options" :key="option.id"><strong>{{ option.id }}</strong>{{ option.text }}</li></ol>
            <div v-if="selected.answerVisible" class="answer-disclosure"><CheckCircle2 :size="18" /><strong>当前版本答案：{{ selected.question.correctOptionIds?.join('、') }}</strong><p>{{ selected.question.explanation?.conclusion }}</p></div>
            <div v-else class="answer-hidden"><EyeOff :size="18" /><span>当前版本尚未作答，答案与解析已隐藏。</span></div>
            <div class="topic-section"><h3>知识点</h3><div class="topic-tags"><span v-for="id in selected.summary.topicIds" :key="id">{{ id }}</span></div></div>
            <div class="topic-section"><h3>最近作答</h3><p v-if="!selected.attempts.length">尚无作答记录。</p><div v-else class="attempt-history"><details v-for="attempt in selected.attempts" :key="attempt.id"><summary><CheckCircle2 v-if="attempt.correct" :size="15" /><XCircle v-else :size="15" />V{{ attempt.questionVersion }} · {{ attempt.selectedOptionIds.join('、') }} · {{ formatDate(attempt.answeredAt) }}</summary><p>{{ attempt.question.stem }}</p><ol class="question-detail-options"><li v-for="option in attempt.question.options" :key="option.id"><strong>{{ option.id }}</strong>{{ option.text }}</li></ol><p>当时答案：{{ attempt.question.correctOptionIds?.join('、') }}</p><p>{{ attempt.question.explanation?.conclusion }}</p></details></div></div>
            <div class="topic-section"><h3>来源</h3><p v-if="!selected.summary.sources.length">暂无来源。</p><a v-for="(source, index) in selected.summary.sources" v-else :key="index" :href="source.url" target="_blank" rel="noreferrer">{{ source.title || source.url }}</a></div>
          </template>
          <div v-else class="catalog-detail-empty"><BookOpen :size="34" /><span>选择一道题查看详情</span></div>
        </aside>
      </section>
    </template>
  </main>
</template>

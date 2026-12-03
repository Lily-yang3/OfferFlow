import { QueryClientProvider, useMutation } from '@tanstack/react-query'
import type { ReactNode } from 'react'
import { BrowserRouter, Link, NavLink, Navigate, Outlet, Route, Routes, useLocation, useOutletContext } from 'react-router'
import { api, ApiError, resetSessionRequests } from './api/client'
import type { User } from './api/client'
import { queryClient, setSession, useSession } from './session'
import { ErrorNotice, Loading } from './components/Feedback'
import { lazyPage, RouteLoading } from './components/RouteLoading'
import { LoginPage } from './features/LoginPage'
import { NotificationNav } from './features/notifications/NotificationNav'
import { PrivateDataBoundary } from './privateData'
import type { PrivateDataDomain } from './privateData'

const ApplicationBoard = lazyPage(() => import('./features/ApplicationBoard').then((module) => module.ApplicationBoard))
const CreateApplicationPage = lazyPage(() => import('./features/ApplicationForms').then((module) => module.CreateApplicationPage))
const ApplicationDetailPage = lazyPage(() => import('./features/ApplicationDetail').then((module) => module.ApplicationDetailPage))
const CalendarPage = lazyPage(() => import('./features/calendar/CalendarPage').then((module) => module.CalendarPage))
const LearningPage = lazyPage(() => import('./features/learning/LearningPage').then((module) => module.LearningPage))
const CreateQuestionPage = lazyPage(() => import('./features/learning/QuestionPages').then((module) => module.CreateQuestionPage))
const QuestionDetailPage = lazyPage(() => import('./features/learning/QuestionPages').then((module) => module.QuestionDetailPage))
const CreateTaskPage = lazyPage(() => import('./features/learning/TaskPages').then((module) => module.CreateTaskPage))
const TaskDetailPage = lazyPage(() => import('./features/learning/TaskPages').then((module) => module.TaskDetailPage))
const OverviewPage = lazyPage(() => import('./features/OverviewPage').then((module) => module.OverviewPage))
const InterviewAssetsPage = lazyPage(() => import('./features/assets/InterviewAssets').then((module) => module.InterviewAssetsPage))
const InterviewEvidencePage = lazyPage(() => import('./features/evidence/InterviewEvidence').then((module) => module.InterviewEvidencePage))
const InterviewAnalysesPage = lazyPage(() => import('./features/analyses/AnalysisPages').then((module) => module.InterviewAnalysesPage))
const CreateAnalysisPage = lazyPage(() => import('./features/analyses/AnalysisPages').then((module) => module.CreateAnalysisPage))
const AnalysisDetailPage = lazyPage(() => import('./features/analyses/AnalysisPages').then((module) => module.AnalysisDetailPage))
const AnalysisPlansPage = lazyPage(() => import('./features/plans/PlanPages').then((module) => module.AnalysisPlansPage))
const PlanDetailPage = lazyPage(() => import('./features/plans/PlanPages').then((module) => module.PlanDetailPage))
const NotificationCenter = lazyPage(() => import('./features/notifications/NotificationCenter').then((module) => module.NotificationCenter))
const InterviewRemindersPage = lazyPage(() => import('./features/notifications/InterviewReminders').then((module) => module.InterviewRemindersPage))

function Brand() {
  return <Link className="brand" to="/applications" aria-label="OfferFlow 投递看板"><span className="brand-mark" aria-hidden="true">OF</span><span>OfferFlow</span></Link>
}

function PrivateRoute({ domains, children }: { domains: readonly PrivateDataDomain[]; children: ReactNode }) {
  const user = useOutletContext<User>()
  return <PrivateDataBoundary owner={user.id} domains={domains}>{children}</PrivateDataBoundary>
}

function AuthenticatedLayout() {
  const session = useSession()
  const { pathname } = useLocation()
  const logout = useMutation({
    mutationKey: ['logout', session.data?.id],
    mutationFn: () => {
      if (!session.data) throw new ApiError(401, 'UNAUTHENTICATED', '请重新登录。')
      return api.logout(session.data.id)
    },
    onMutate: () => resetSessionRequests(),
    onSuccess: () => setSession(null),
  })
  if (session.isPending) return <Loading text="正在确认登录状态…" />
  if (session.isError) return <ErrorNotice error={session.error} onRetry={() => { void session.refetch() }} />
  if (!session.data) return <Navigate to="/login" replace />
  return (
    <>
      <header className="site-header"><Brand />
        <div className="account-menu"><span className="local-label">仅本地 · 合成演示</span><span>{session.data.display_name}</span>
          <button className="text-button" onClick={() => logout.mutate()} disabled={logout.isPending}>{logout.isPending ? '正在退出…' : '退出登录'}</button>
        </div>
      </header>
      <nav className="workspace-nav" aria-label="工作台导航">
        <NavLink to="/overview">我的总览</NavLink><NavLink to="/applications">投递看板</NavLink>
        <NavLink to="/calendar">日历与可用时间</NavLink><NavLink to="/learning">问题与学习</NavLink>
        <PrivateDataBoundary owner={session.data.id} domains={['notifications']}><NotificationNav owner={session.data.id} /></PrivateDataBoundary>
      </nav>
      <ErrorNotice error={logout.error} />
      <RouteLoading key={`${session.data.id}:${pathname}`}>
        <Outlet context={session.data} />
      </RouteLoading>
    </>
  )
}

export function AppRoutes() {
  return (
    <div className="app-shell">
      <Routes>
        <Route path="/login" element={<><header className="site-header"><Brand /><span className="local-label">全栈求职工作台 · 本地预览</span></header><LoginPage /></>} />
        <Route element={<AuthenticatedLayout />}>
          <Route path="/applications" element={<ApplicationBoard />} />
          <Route path="/applications/new" element={<CreateApplicationPage />} />
          <Route path="/applications/:id" element={<ApplicationDetailPage />} />
          <Route path="/applications/:id/interviews/:interview/materials" element={<InterviewAssetsPage />} />
          <Route path="/applications/:id/interviews/:interview/evidence" element={<InterviewEvidencePage />} />
          <Route path="/applications/:id/interviews/:interview/analyses" element={<InterviewAnalysesPage />} />
          <Route path="/applications/:id/interviews/:interview/analyses/new" element={<CreateAnalysisPage />} />
          <Route path="/applications/:id/interviews/:interview/analyses/:analysis" element={<AnalysisDetailPage />} />
          <Route path="/applications/:id/interviews/:interview/analyses/:analysis/plans" element={<AnalysisPlansPage />} />
          <Route path="/applications/:id/interviews/:interview/analyses/:analysis/plans/:plan" element={<PlanDetailPage />} />
          <Route path="/applications/:id/interviews/:interview/reminders" element={<PrivateRoute domains={['reminders']}><InterviewRemindersPage /></PrivateRoute>} />
          <Route path="/notifications" element={<PrivateRoute domains={['notifications']}><NotificationCenter /></PrivateRoute>} />
          <Route path="/calendar" element={<PrivateRoute domains={['calendar', 'learning_tasks']}><CalendarPage /></PrivateRoute>} />
          <Route path="/overview" element={<PrivateRoute domains={['learning_tasks', 'calendar']}><OverviewPage /></PrivateRoute>} />
          <Route path="/learning" element={<PrivateRoute domains={['learning_tasks']}><LearningPage /></PrivateRoute>} />
          <Route path="/learning/questions/new" element={<CreateQuestionPage />} />
          <Route path="/learning/questions/:id" element={<QuestionDetailPage />} />
          <Route path="/learning/tasks/new" element={<PrivateRoute domains={['learning_tasks']}><CreateTaskPage /></PrivateRoute>} />
          <Route path="/learning/tasks/:id" element={<PrivateRoute domains={['learning_tasks']}><TaskDetailPage /></PrivateRoute>} />
          <Route path="/" element={<Navigate to="/applications" replace />} />
        </Route>
        <Route path="*" element={<main className="page"><h1>页面不存在</h1><Link className="back-link" to="/applications">返回投递看板</Link></main>} />
      </Routes>
      <footer className="site-footer"><span>OfferFlow · 求职有序，成长有据</span><span>开发实现 → 代码审查 → 逐单元测试 → 联调验收</span></footer>
    </div>
  )
}

export function App() {
  return <QueryClientProvider client={queryClient}><BrowserRouter><AppRoutes /></BrowserRouter></QueryClientProvider>
}

import { QueryClientProvider, useMutation } from '@tanstack/react-query'
import { BrowserRouter, Link, NavLink, Navigate, Outlet, Route, Routes } from 'react-router'
import { api, ApiError, resetSessionRequests } from './api/client'
import { queryClient, setSession, useSession } from './session'
import { ErrorNotice, Loading } from './components/Feedback'
import { LoginPage } from './features/LoginPage'
import { ApplicationBoard } from './features/ApplicationBoard'
import { CreateApplicationPage } from './features/ApplicationForms'
import { ApplicationDetailPage } from './features/ApplicationDetail'
import { CalendarPage } from './features/calendar/CalendarPage'
import { LearningPage } from './features/learning/LearningPage'
import { CreateQuestionPage, QuestionDetailPage } from './features/learning/QuestionPages'
import { CreateTaskPage, TaskDetailPage } from './features/learning/TaskPages'
import { OverviewPage } from './features/OverviewPage'
import { InterviewAssetsPage } from './features/assets/InterviewAssets'
import { NotificationCenter, NotificationNav } from './features/notifications/NotificationCenter'
import { InterviewRemindersPage } from './features/notifications/InterviewReminders'
import { InterviewEvidencePage } from './features/evidence/InterviewEvidence'

function Brand() {
  return <Link className="brand" to="/applications" aria-label="OfferFlow 投递看板"><span className="brand-mark" aria-hidden="true">OF</span><span>OfferFlow</span></Link>
}

function AuthenticatedLayout() {
  const session = useSession()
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
        <NotificationNav owner={session.data.id} />
      </nav>
      <ErrorNotice error={logout.error} />
      <Outlet key={session.data.id} context={session.data} />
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
          <Route path="/applications/:id/interviews/:interview/reminders" element={<InterviewRemindersPage />} />
          <Route path="/notifications" element={<NotificationCenter />} />
          <Route path="/calendar" element={<CalendarPage />} />
          <Route path="/overview" element={<OverviewPage />} />
          <Route path="/learning" element={<LearningPage />} />
          <Route path="/learning/questions/new" element={<CreateQuestionPage />} />
          <Route path="/learning/questions/:id" element={<QuestionDetailPage />} />
          <Route path="/learning/tasks/new" element={<CreateTaskPage />} />
          <Route path="/learning/tasks/:id" element={<TaskDetailPage />} />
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

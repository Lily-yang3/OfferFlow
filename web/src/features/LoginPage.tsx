import { useForm } from 'react-hook-form'
import { zodResolver } from '@hookform/resolvers/zod'
import { useMutation } from '@tanstack/react-query'
import { Navigate } from 'react-router'
import { z } from 'zod'
import { api, resetSessionRequests } from '../api/client'
import { setSession, useSession } from '../session'
import { BackendHealth } from '../components/BackendHealth'
import { ErrorNotice, FieldError, Loading } from '../components/Feedback'

const loginSchema = z.object({
  username: z.string().trim().regex(/^[a-z0-9._-]{3,48}$/i, '请输入有效的本地账号。'),
  password: z.string().min(1, '请输入密码。').refine(
    (value) => new TextEncoder().encode(value).length <= 72, '密码不能超过 72 个 UTF-8 字节。',
  ),
})

export function LoginPage() {
  const session = useSession()
  const { register, handleSubmit, formState: { errors } } = useForm<z.infer<typeof loginSchema>>({
    resolver: zodResolver(loginSchema), defaultValues: { username: 'demo-a', password: '' },
  })
  const login = useMutation({
    mutationFn: (input: z.infer<typeof loginSchema>) => api.login(input.username, input.password),
    onMutate: () => resetSessionRequests(),
    onSuccess: setSession,
  })

  if (session.isPending) return <Loading text="正在确认登录状态…" />
  if (session.data) return <Navigate to="/applications" replace />
  if (session.isError) return <ErrorNotice error={session.error} onRetry={() => { void session.refetch() }} />

  return (
    <main className="login-layout">
      <section className="login-story" aria-labelledby="login-title">
        <span className="phase-label">OFFERFLOW / 本地开发版</span>
        <h1 id="login-title">求职有序，<br />每一步都看得见。</h1>
        <p className="hero-description">把心仪岗位、每次投递和面试进展放在一起。先建立清晰的求职记录，再逐步接入有据可查的智能复盘。</p>
        <ol className="entry-notes">
          <li><strong>投递看板</strong><span>按阶段跟进，用筛选找到重点。</span></li>
          <li><strong>资料留痕</strong><span>JD 与简历保存版本，旧记录不被覆盖。</span></li>
          <li><strong>多轮面试</strong><span>记录轮次、状态与备注，不再散落各处。</span></li>
        </ol>
        <BackendHealth />
      </section>
      <section className="panel login-panel" aria-labelledby="sign-in-title">
        <span className="section-label">先从一条真实的业务流程开始</span>
        <h2 id="sign-in-title">登录本地工作台</h2>
        <p className="muted">目前仅提供两个独立的合成演示账号，不开放注册。</p>
        <form className="form-stack" onSubmit={handleSubmit((value) => login.mutate(value))} noValidate>
          <fieldset className="form-stack" disabled={login.isPending}>
          <label>账号
            <input autoComplete="username" {...register('username')} aria-invalid={Boolean(errors.username)} />
            <FieldError message={errors.username?.message} />
          </label>
          <label>密码
            <input type="password" autoComplete="current-password" {...register('password')} aria-invalid={Boolean(errors.password)} />
            <FieldError message={errors.password?.message} />
          </label>
          <ErrorNotice error={login.error} />
          <button className="button" type="submit" disabled={login.isPending}>
            {login.isPending ? '正在登录…' : '进入工作台'}
          </button>
          </fieldset>
        </form>
        <div className="credential-note">
          <strong>本机演示说明</strong>
          <p>账号为 <code>demo-a</code> 或 <code>demo-b</code>。密码在项目本地 <code>.env.app</code> 的 <code>OFFERFLOW_DEMO_PASSWORD</code> 中，不会展示在网页或写入仓库。</p>
          <p>请仅录入合成资料。日历、录音上传、Agent 和外部模型尚未接入。</p>
        </div>
      </section>
    </main>
  )
}

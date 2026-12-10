import { useEffect, useId, useRef, useState } from 'react'
import { Link } from 'react-router'
import './demo.css'

const stages = [
  { id: 'WISHLIST', label: '待投递' },
  { id: 'SUBMITTED', label: '已投递' },
  { id: 'INTERVIEWING', label: '面试中' },
  { id: 'OFFER', label: '已获 Offer' },
] as const
type Stage = typeof stages[number]['id']
type SampleApplication = { id: string; company: string; role: string; note: string; stage: Stage }
type SampleTask = { id: string; title: string; minutes: number; completed: boolean }
type ReviewStep = 'review' | 'confirm' | 'added'

function initialApplications(): SampleApplication[] {
  return [
    { id: 'cedar', company: '晨杉科技', role: '后端开发工程师', note: '整理岗位要求，准备投递。', stage: 'WISHLIST' },
    { id: 'shore', company: '北岸设计', role: '前端开发工程师', note: '已投递，等待下一步反馈。', stage: 'SUBMITTED' },
    { id: 'field', company: '原野数据', role: '平台开发工程师', note: '技术面试前，复习事务与重试。', stage: 'INTERVIEWING' },
  ]
}
function initialTasks(): SampleTask[] {
  return [{ id: 'manual', title: '整理一份岗位要求清单', minutes: 15, completed: false }]
}
const candidates = [
  { id: 'transactions', title: '用一个并发场景讲清事务隔离', minutes: 30 },
  { id: 'retries', title: '整理重试与幂等的验证步骤', minutes: 20 },
] as const

export function WelcomePage() {
  return <main className="page public-page">
    <section className="public-hero" aria-labelledby="welcome-title">
      <div>
        <span className="phase-label">OFFERFLOW / 求职管理与成长记录</span>
        <h1 id="welcome-title">把每次投递，<br />变成有准备的下一步。</h1>
        <p className="hero-description">岗位进展、面试安排、资料与学习计划，放在同一个工作台。记录真实进展，也为每次复盘保留依据。</p>
        <div className="form-actions public-actions">
          <Link className="button" to="/demo">免登录体验样例</Link>
          <Link className="button button--plain" to="/login">进入本地工作台</Link>
        </div>
        <p className="public-caption">无需账号或后台连接。样例体验只使用当前页面内存，不上传资料、不调用模型，也不修改任何账号。</p>
      </div>
      <section className="public-tour panel" aria-labelledby="tour-title">
        <div className="public-tour-heading"><h2 id="tour-title">从机会到行动</h2><span className="demo-badge">功能导览 · 非运行结果</span></div>
        <ol>
          <li><span aria-hidden="true">01</span><div><h3>跟进机会</h3><p>看清投递阶段，保留岗位与简历版本。</p></div></li>
          <li><span aria-hidden="true">02</span><div><h3>安排准备</h3><p>把面试、可用时间和学习任务放到一起。</p></div></li>
          <li><span aria-hidden="true">03</span><div><h3>带着依据改进</h3><p>查看证据，审核建议，再明确确认下一步。</p></div></li>
        </ol>
        <p className="public-tour-note">建议不等于已执行。正式计划需要明确确认。</p>
      </section>
    </section>

    <section className="public-features" aria-label="工作台能力与当前边界">
      <article className="panel"><span className="section-label">业务记录</span><h2>不靠记忆跟进求职</h2>
        <p>投递看板、面试轮次、日历、学习任务与站内通知已接通本地业务。资料保留版本，冲突和失败明确反馈。</p></article>
      <article className="panel"><span className="section-label">资料与证据</span><h2>让复盘有迹可循</h2>
        <p>本地账号可保存并核验原件，查看媒体、整理证据。删除区分原件与派生清理，不把处理中显示成已完成。</p></article>
      <article className="panel"><span className="section-label">识别与模拟边界</span><h2>区分实际识别与模拟</h2>
        <p>确定性模拟与本机语音识别分别标明来源。已安装中文资产的 macOS 可明确启用本机识别，保留原始误字；外部协议默认关闭。本页样例不调用任何模型，不以流程或单个合成样本代表识别质量。</p></article>
    </section>
    <section className="panel public-engineering" aria-labelledby="engineering-title">
      <div><h2 id="engineering-title">可追溯的工程记录</h2>
        <p>实现范围、失败与修正、代码审查和实际验证分别记录在本机 README 与 task.md。当前为本地开发预览，尚未公网部署。</p>
        <div className="project-facts"><span>React · TypeScript</span><span>Spring Boot · MySQL</span><span>真实本地业务 + 标记清晰的流程模拟</span></div>
      </div>
      <div><a className="button button--plain" href="https://github.com/Lily-yang3/OfferFlow" target="_blank" rel="noopener noreferrer">查看代码仓库</a>
        <p className="public-caption">源码仓库不是线上演示地址；实际运行版本以本机演示指南为准。</p></div>
    </section>
  </main>
}

export function DemoPage() {
  const instance = useId()
  const [applications, setApplications] = useState(initialApplications)
  const [tasks, setTasks] = useState(initialTasks)
  const [selected, setSelected] = useState<string[]>(() => candidates.map((item) => item.id))
  const [reviewed, setReviewed] = useState(false)
  const [step, setStep] = useState<ReviewStep>('review')
  const [notice, setNotice] = useState('可以调整样例阶段，或从下面的预生成报告开始审核。')
  const [error, setError] = useState<string | null>(null)
  const board = useRef<HTMLDivElement>(null)
  const focusApplication = useRef<string | null>(null)
  const heading = useRef<HTMLHeadingElement>(null)
  const focusReview = useRef(false)
  useEffect(() => {
    if (focusApplication.current) {
      board.current?.querySelector<HTMLSelectElement>(`[data-sample-application="${focusApplication.current}"]`)?.focus()
    }
    focusApplication.current = null
  }, [applications])
  useEffect(() => {
    if (focusReview.current) heading.current?.focus()
    focusReview.current = false
  }, [step])

  function moveStep(next: ReviewStep) {
    focusReview.current = true
    setStep(next)
  }
  function changeStage(application: SampleApplication, value: string) {
    const stage = stages.find((item) => item.id === value)
    if (!stage) {
      setError('无法识别这个样例阶段，请重新选择或重置样例。')
      return
    }
    setError(null)
    focusApplication.current = application.id
    setApplications((current) => current.map((item) => item.id === application.id ? { ...item, stage: stage.id } : item))
    setNotice(`${application.company}已移到「${stage.label}」。只更新当前演示，没有修改账号数据。`)
  }
  function reset() {
    focusApplication.current = null
    focusReview.current = false
    setApplications(initialApplications())
    setTasks(initialTasks())
    setSelected(candidates.map((item) => item.id))
    setReviewed(false)
    setStep('review')
    setError(null)
    setNotice('样例已重置。当前页面之外的账号、页面和数据不受影响。')
  }
  const chosen = candidates.filter((item) => selected.includes(item.id))
  function applyPlan() {
    if (step !== 'confirm' || !reviewed || chosen.length === 0) {
      setError('请先选择建议并核对内容，再明确确认加入临时清单。')
      return
    }
    setTasks((current) => [...current, ...chosen.filter((item) => !current.some((task) => task.id === item.id))
      .map((item) => ({ ...item, completed: false }))])
    moveStep('added')
    setNotice('已加入当前页面的临时学习清单，没有提交正式计划或创建真实日程。')
  }

  return <main className="page demo-page">
    <div className="page-heading">
      <div><span className="phase-label">合成样例 · 与账号隔离</span><h1>临时演示工作区</h1></div>
      <button className="button button--plain" type="button" onClick={reset}>重置样例</button>
    </div>
    <div className="demo-scope-note">
      <strong>只在当前页面暂存，刷新或重新进入后重置。</strong>
      <p>公司、岗位和报告均为预生成样例，不代表真实求职或模型结果。本页不读取账号、不保存到浏览器存储或服务器，不提供文件上传、收费调用和邮件功能。</p>
    </div>
    <nav className="demo-jump-links" aria-label="样例流程"><a href="#demo-board">1. 调整投递</a><a href="#demo-agenda">2. 查看日程</a><a href="#demo-review">3. 审核建议</a><a href="#demo-tasks">4. 完成准备</a></nav>
    <p className="demo-notice" role="status">{notice}</p>
    {error && <p className="error-notice" role="alert">{error}</p>}
    <dl className="demo-summary" aria-label="当前页面的样例状态">
      <div><dt>样例投递</dt><dd>{applications.length}<small>条</small></dd></div>
      <div><dt>待完成临时任务</dt><dd>{tasks.filter((item) => !item.completed).length}<small>项</small></dd></div>
      <div><dt>样例计划</dt><dd className="demo-summary-label">{step === 'added' ? '已加入临时清单' : '等待明确确认'}</dd></div>
    </dl>

    <section id="demo-board" className="demo-section" aria-labelledby="demo-board-title">
      <div className="section-heading"><h2 id="demo-board-title">让进展看得见</h2><span className="demo-badge">每个阶段都可用键盘选择</span></div>
      <div ref={board} className="demo-board">
        {stages.map((stage) => <section key={stage.id} className="demo-column" aria-label={`${stage.label}样例投递`}>
          <h3>{stage.label}<span>{applications.filter((item) => item.stage === stage.id).length}</span></h3>
          <ul>{applications.filter((item) => item.stage === stage.id).map((application) => <li key={application.id} className="demo-application">
            <h4>{application.company}</h4><p>{application.role}</p><p className="demo-application-note">{application.note}</p>
            <label htmlFor={`${instance}-${application.id}`}>{application.company}的样例阶段</label>
            <select id={`${instance}-${application.id}`} data-sample-application={application.id} value={application.stage} onChange={(event) => changeStage(application, event.currentTarget.value)}>
              {stages.map((item) => <option value={item.id} key={item.id}>{item.label}</option>)}
            </select>
          </li>)}</ul>
          {!applications.some((item) => item.stage === stage.id) && <p className="demo-empty">可把样例移到这里，看看变化。</p>}
        </section>)}
      </div>
    </section>

    <section id="demo-agenda" className="panel demo-section demo-agenda" aria-labelledby="demo-agenda-title">
      <div className="section-heading"><h2 id="demo-agenda-title">给下一次面试留好准备时间</h2><span className="demo-badge">只读的固定日程样例</span></div>
      <p><time dateTime="2026-06-09">2026 年 6 月 9 日，星期二</time> · 上海时间 Asia/Shanghai（UTC+08:00）</p>
      <ol>
        <li><div className="demo-agenda-time"><time dateTime="2026-06-09T09:00:00+08:00">09:00</time><span>—</span><time dateTime="2026-06-09T09:30:00+08:00">09:30</time></div>
          <div><h3>复习事务与重试</h3><p>自主准备样例 · 给回答补上失败与恢复的例子。</p></div></li>
        <li><div className="demo-agenda-time"><time dateTime="2026-06-09T10:00:00+08:00">10:00</time><span>—</span><time dateTime="2026-06-09T10:45:00+08:00">10:45</time></div>
          <div><h3>原野数据 · 技术面试</h3><p>面试预约样例 · 与上面的样例投递对应。</p></div></li>
      </ol>
      <p className="public-caption">这里不是今天的真实日历。阶段调整和下方的临时清单不会修改这两条固定样例；真正排期需要登录并明确确认时区。</p>
    </section>

    <div className="demo-workflow-grid">
      <section id="demo-review" className="panel demo-section" aria-labelledby="demo-review-title">
        <span className="demo-badge">预生成文字样例 · 不是实时模型分析</span>
        <h2 id="demo-review-title">先看依据，再决定行动</h2>
        <p>样例观察：回答提到了事务，但没有展开失败回滚与重复请求的处理。可以把下一次准备拆成两个小任务。</p>
        <details className="demo-evidence"><summary>查看这条样例的证据摘录</summary>
          <blockquote>“创建订单时，我会用事务保证一致性；遇到失败就重试。”</blockquote>
          <p>摘录为手工编写的合成文字，不是录音转写、OCR 或真实面试评价。</p>
        </details>
        <h3 ref={heading} tabIndex={-1} className="demo-review-heading">
          {step === 'review' ? '第一步：核对样例建议' : step === 'confirm' ? '第二步：明确确认' : '已加入临时清单'}
        </h3>
        {step === 'review' && <>
          <div className="demo-options">{candidates.map((item) => <label key={item.id} className="demo-option">
            <input type="checkbox" checked={selected.includes(item.id)} onChange={(event) => {
              const checked = event.currentTarget.checked
              setSelected((current) => checked ? [...current, item.id] : current.filter((id) => id !== item.id))
              setReviewed(false)
            }} />
            <span>{item.title}<small>{item.minutes} 分钟 · 未排期的样例建议</small></span>
          </label>)}</div>
          <label className="demo-option demo-acknowledgement"><input type="checkbox" checked={reviewed} onChange={(event) => setReviewed(event.currentTarget.checked)} />
            <span>我已核对所选样例内容，知道它不会写入真实工作台。</span></label>
          <p className="public-caption">{chosen.length ? '核对后还需要下一步明确确认，不会立即新增任务。' : '请至少选择一项样例建议。'}</p>
          <button type="button" className="button" disabled={!reviewed || chosen.length === 0} onClick={() => moveStep('confirm')}>核对后进入确认</button>
        </>}
        {step === 'confirm' && <div className="demo-confirm">
          <p>将以下 {chosen.length} 项加入本页面的临时学习清单；不向账号提交计划，也不创建真实日程。</p>
          <ul>{chosen.map((item) => <li key={item.id}>{item.title} · {item.minutes} 分钟</li>)}</ul>
          <div className="form-actions"><button type="button" className="button" onClick={applyPlan}>确认加入临时清单</button>
            <button type="button" className="button button--plain" onClick={() => { setReviewed(false); moveStep('review') }}>返回修改</button></div>
        </div>}
        {step === 'added' && <p className="demo-applied">仅更新了当前页面的样例。可在临时清单体验完成任务，或使用「重置样例」重新开始。</p>}
      </section>
      <section id="demo-tasks" className="panel demo-section" aria-labelledby="demo-tasks-title">
        <span className="section-label">小步准备，留下进展</span><h2 id="demo-tasks-title">临时学习清单</h2>
        <p>先有一项手工样例任务。审核确认后，所选建议才会出现在这里。</p>
        <ul className="demo-task-list">{tasks.map((task) => <li key={task.id} className={task.completed ? 'demo-task demo-task--completed' : 'demo-task'}>
          <div><h3>{task.title}</h3><p>{task.minutes} 分钟 · {task.completed ? '演示中已完成' : '临时待准备'}</p></div>
          <button type="button" className="button button--plain button--small" aria-label={`${task.completed ? '重新打开' : '完成'}：${task.title}`}
            onClick={() => {
              setTasks((current) => current.map((item) => item.id === task.id ? { ...item, completed: !item.completed } : item))
              setNotice(`已${task.completed ? '重新打开' : '完成'}样例任务「${task.title}」。只更新当前页面。`)
            }}>{task.completed ? '重新打开' : '标记完成'}</button>
        </li>)}</ul>
        <div className="demo-next-step"><h3>要管理自己的记录？</h3><p>登录独立本地账号使用真实业务。当前阶段请只录入合成资料；临时样例不会自动导入账号。</p>
          <Link className="button button--plain" to="/login">进入本地工作台</Link></div>
      </section>
    </div>
  </main>
}

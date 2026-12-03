import { useState } from 'react'
import { useInfiniteQuery, useQuery } from '@tanstack/react-query'
import { Link, useOutletContext, useParams } from 'react-router'
import { z } from 'zod'
import { api, interviewStatuses, stages } from '../api/client'
import type { Application, Interview, Material, User } from '../api/client'
import { ErrorNotice, Loading } from '../components/Feedback'
import { isCurrentUser } from '../session'
import { InterviewEditor, MaterialEditor, MetadataEditor } from './ApplicationForms'
import { formatRange } from './calendar/time'

type Editor =
  | { kind: 'metadata'; application: Application }
  | { kind: 'materials'; application: Application; material: Material }
  | { kind: 'interview'; application: Application; interview?: Interview }

export function ApplicationDetailPage() {
  const { id } = useParams()
  if (!id || !z.uuid().safeParse(id).success) return <ErrorNotice error={new Error('投递编号格式不正确。')} />
  return <ApplicationDetail key={id} id={id} />
}

function ApplicationDetail({ id }: { id: string }) {
  const user = useOutletContext<User>()
  const [editor, setEditor] = useState<Editor | null>(null)
  const [saved, setSaved] = useState('')
  const detail = useQuery({
    queryKey: ['application', user.id, id],
    enabled: () => isCurrentUser(user.id),
    queryFn: ({ signal }) => api.application(user.id, id, signal),
  })
  const materials = useInfiniteQuery({
    queryKey: ['materials', user.id, id],
    enabled: () => isCurrentUser(user.id) && Boolean(detail.data),
    initialPageParam: -1,
    queryFn: ({ pageParam, signal }) => api.materials(user.id, id, pageParam < 0 ? undefined : pageParam, signal),
    getNextPageParam: (last) => last.next_before ?? undefined,
  })
  const interviews = useInfiniteQuery({
    queryKey: ['interviews', user.id, id],
    enabled: () => isCurrentUser(user.id) && Boolean(detail.data),
    initialPageParam: '',
    queryFn: ({ pageParam, signal }) => api.interviews(user.id, id, pageParam, signal),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
  })
  const history = useInfiniteQuery({
    queryKey: ['history', user.id, id],
    enabled: () => isCurrentUser(user.id) && Boolean(detail.data),
    initialPageParam: -1,
    queryFn: ({ pageParam, signal }) => api.history(user.id, id, pageParam < 0 ? undefined : pageParam, signal),
    getNextPageParam: (last) => last.next_before ?? undefined,
  })
  const application = detail.data
  const revisions = materials.data?.pages.flatMap((page) => page.items) ?? []
  const rounds = interviews.data?.pages.flatMap((page) => page.items) ?? []
  const changes = history.data?.pages.flatMap((page) => page.items) ?? []
  const onSaved = () => { setEditor(null); setSaved('修改已保存。历史资料仍然保留。') }
  const onCancel = () => setEditor(null)

  if (detail.isPending) return <Loading />
  if (!application || detail.isError) return <main className="page"><Link className="back-link" to="/applications">← 返回投递看板</Link>
    <ErrorNotice error={detail.error} onRetry={() => { void detail.refetch() }} /></main>

  return (
    <main className="page narrow-page">
      <Link className="back-link" to="/applications">← 返回投递看板</Link>
      <div className="page-heading detail-heading">
        <div><span className="stage-pill">{stages.find((stage) => stage.value === application.stage)?.label}</span>
          <h1>{application.company_name}</h1><p className="detail-job">{application.job_title}</p></div>
        <button className="button button--plain" disabled={Boolean(editor)} onClick={() => { setSaved(''); setEditor({ kind: 'metadata', application }) }}>编辑投递</button>
      </div>
      <section className="panel record-summary" aria-label="当前投递信息">
        <div><span>来源</span><strong>{application.source || '未填写'}</strong></div>
        <div><span>资料版本</span><strong>第 {application.material_revision} 版</strong></div>
        <div><span>数据版本</span><strong>{application.version}</strong></div>
        <div><span>跟进日期 · 非日程</span><strong>{application.follow_up_date || '未设置'}</strong></div>
        <p className="preserve-lines">{application.notes || '尚未添加投递备注。'}</p>
      </section>
      <div className="form-actions detail-section">
        <Link className="button button--small button--plain" to={`/learning/questions/new?application=${id}`}>记录岗位问题</Link>
        <Link className="button button--small button--plain" to={`/learning/tasks/new?application=${id}`}>新建准备任务</Link>
        <Link className="back-link" to={`/learning?application=${id}&status=`}>查看相关学习记录</Link>
      </div>
      {saved && <p className="success-notice" role="status">{saved}</p>}
      {editor?.kind === 'metadata' && <MetadataEditor application={editor.application} owner={user.id} onSaved={onSaved} onCancel={onCancel} />}
      {editor?.kind === 'materials' && <MaterialEditor application={editor.application} material={editor.material} owner={user.id} onSaved={onSaved} onCancel={onCancel} />}
      {editor?.kind === 'interview' && <InterviewEditor application={editor.application} interview={editor.interview} owner={user.id} onSaved={onSaved} onCancel={onCancel} />}

      <section className="detail-section" aria-labelledby="rounds-title">
        <div className="section-heading"><div><span className="section-label">记录每一轮进展</span><h2 id="rounds-title">面试轮次</h2></div>
          <button className="button button--small button--plain" disabled={Boolean(editor)} onClick={() => { setSaved(''); setEditor({ kind: 'interview', application }) }}>＋ 新增面试</button>
        </div>
        <p className="muted">预约时间来自统一日历。取消轮次会同时取消当前预约；仅取消预约则保留轮次。站内提醒默认关闭，可在每轮中明确设置。</p>
        <ErrorNotice error={interviews.error} onRetry={() => { void interviews.refetch() }} />
        {interviews.isPending && <Loading />}
        {!interviews.isPending && !interviews.isError && !rounds.length && <div className="empty-panel">暂无面试轮次，收到邀请后可从这里开始记录。</div>}
        <div className="round-list">
          {rounds.map((round) => (
            <article key={round.id} className="panel round-card">
              <div><span className="round-status">{interviewStatuses.find((status) => status.value === round.status)?.label}</span><h3>{round.round_name}</h3>
                <p className="preserve-lines">{round.notes || '暂无备注。'}</p>
                <p>{round.scheduled_start && round.scheduled_end ? `预约：${formatRange(round.scheduled_start, round.scheduled_end, user.time_zone)}（${user.time_zone}）` : '尚无有效预约。'}</p></div>
              <div className="round-actions"><button className="text-button" disabled={Boolean(editor)} onClick={() => { setSaved(''); setEditor({ kind: 'interview', application, interview: round }) }}
                aria-label={`编辑${round.round_name}`}>编辑</button>
                <Link className="button button--small button--plain" to={`/applications/${id}/interviews/${round.id}/reminders`}>面试详情 / 提醒</Link>
                <Link className="button button--small button--plain" to={`/applications/${id}/interviews/${round.id}/materials`}>面试素材 / 上传</Link>
                <Link className="button button--small button--plain" to={`/applications/${id}/interviews/${round.id}/analyses`}>模拟复盘 / 报告</Link>
                <Link className="button button--small button--plain" to={`/learning/questions/new?application=${id}&interview=${round.id}`}>记录这轮问题</Link>
                {round.calendar_event_id ? <Link className="button button--small button--plain" to={`/calendar?event=${round.calendar_event_id}`}>查看预约 / 改期</Link>
                  : round.status === 'PLANNED' && <Link className="button button--small button--plain" to={`/calendar?application=${id}&interview=${round.id}`}>安排日程</Link>}
              </div>
            </article>
          ))}
        </div>
        {interviews.hasNextPage && <button className="button button--plain load-more" disabled={interviews.isFetchingNextPage}
          onClick={() => { void interviews.fetchNextPage() }}>加载更多面试轮次</button>}
      </section>

      <section className="detail-section" aria-labelledby="materials-title">
        <div className="section-heading"><div><span className="section-label">保留当时的输入，而不是覆盖过去</span><h2 id="materials-title">JD 与简历版本</h2></div>
          <button className="button button--small button--plain" disabled={Boolean(editor) || !revisions[0] || materials.isError || revisions[0].revision !== application.material_revision}
            onClick={() => { if (revisions[0]) { setSaved(''); setEditor({ kind: 'materials', application, material: revisions[0] }) } }}>＋ 新增资料版本</button>
        </div>
        <ErrorNotice error={materials.error} onRetry={() => { void materials.refetch() }} />
        {materials.isPending && <Loading />}
        {!materials.isPending && !materials.isError && !revisions.length && <ErrorNotice error={new Error('资料版本缺失，请重新加载或检查服务。')}
          onRetry={() => { void materials.refetch() }} />}
        {revisions.map((revision, index) => (
          <details className="material-revision" key={revision.revision} open={index === 0}>
            <summary><strong>第 {revision.revision} 版</strong><span>{revision.revision === application.material_revision ? '当前版本' : '历史快照 · 只读'}</span><time dateTime={revision.created_at}>{new Date(revision.created_at).toLocaleString('zh-CN', { timeZone: user.time_zone })} ({user.time_zone})</time></summary>
            <div className="material-content">
              <section><h3>JD 文本</h3><pre>{revision.jd_content || '未提供 JD。'}</pre></section>
              <section><h3>简历文本</h3><pre>{revision.resume_content || '未提供简历。'}</pre></section>
            </div>
          </details>
        ))}
        {materials.hasNextPage && <button className="button button--plain load-more" disabled={materials.isFetchingNextPage}
          onClick={() => { void materials.fetchNextPage() }}>加载更早的资料版本</button>}
      </section>
      <section className="detail-section" aria-labelledby="history-title">
        <div className="section-heading"><div><span className="section-label">允许人工更正，保留每一次实际变化</span><h2 id="history-title">阶段变更记录</h2></div></div>
        <p className="muted">按数据版本倒序展示，时间使用账号时区 {user.time_zone}。同一阶段重复提交不会制造一条新记录。</p>
        <ErrorNotice error={history.error} onRetry={() => { void history.refetch() }} />
        {history.isPending && <Loading />}
        <ol className="stage-history">
          {changes.map((change) => (
            <li key={change.application_version}>
              <strong>{change.from_stage ? stages.find((stage) => stage.value === change.from_stage)?.label : '建立投递'} → {stages.find((stage) => stage.value === change.to_stage)?.label}</strong>
              <span>数据版本 {change.application_version} · {new Date(change.changed_at).toLocaleString('zh-CN', { timeZone: user.time_zone })}</span>
            </li>
          ))}
        </ol>
        {history.hasNextPage && <button className="button button--plain load-more" disabled={history.isFetchingNextPage}
          onClick={() => { void history.fetchNextPage() }}>加载更早的阶段记录</button>}
      </section>
    </main>
  )
}

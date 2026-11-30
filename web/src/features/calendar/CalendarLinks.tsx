import { useState } from 'react'
import { useInfiniteQuery, useQuery } from '@tanstack/react-query'
import { Link } from 'react-router'
import { api } from '../../api/client'
import { ErrorNotice } from '../../components/Feedback'
import { isCurrentUser } from '../../session'

export function CalendarLinks({ owner, applicationId, interviewId, onApplication, onInterview, allowInterview, includeEndedRounds = false }: {
  owner: string; applicationId: string; interviewId: string; allowInterview: boolean
  includeEndedRounds?: boolean
  onApplication: (value: string) => void; onInterview: (value: string) => void
}) {
  const [search, setSearch] = useState('')
  const applications = useInfiniteQuery({
    queryKey: ['calendar-applications', owner, search], enabled: () => isCurrentUser(owner),
    initialPageParam: '', queryFn: ({ pageParam, signal }) => api.applications(owner, search, '', pageParam, signal),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
  })
  const selected = useQuery({
    queryKey: ['application', owner, applicationId], enabled: () => isCurrentUser(owner) && Boolean(applicationId),
    queryFn: ({ signal }) => api.application(owner, applicationId, signal),
  })
  const interviews = useInfiniteQuery({
    queryKey: ['interviews', owner, applicationId], enabled: () => isCurrentUser(owner) && Boolean(applicationId) && allowInterview,
    initialPageParam: '', queryFn: ({ pageParam, signal }) => api.interviews(owner, applicationId, pageParam, signal),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
  })
  const selectedRound = useQuery({
    queryKey: ['calendar-round', owner, applicationId, interviewId],
    enabled: () => isCurrentUser(owner) && Boolean(applicationId && interviewId) && allowInterview,
    queryFn: ({ signal }) => api.interview(owner, applicationId, interviewId, signal),
  })
  const choices = applications.data?.pages.flatMap((page) => page.items) ?? []
  if (selected.data && !choices.some((item) => item.id === selected.data.id)) choices.unshift(selected.data)
  const rounds = interviews.data?.pages.flatMap((page) => page.items) ?? []
  if (selectedRound.data && !rounds.some((item) => item.id === selectedRound.data.id)) rounds.unshift(selectedRound.data)
  return <div className="association-fields">
    <label>查找投递<input type="search" value={search} onChange={(event) => setSearch(event.target.value)} maxLength={100} placeholder="按公司或岗位查找" /></label>
    <div className="form-grid">
      <label>关联投递（选填）<select value={applicationId} onChange={(event) => onApplication(event.target.value)}>
        <option value="">不关联投递</option>
        {applicationId && !choices.some((item) => item.id === applicationId) && <option value={applicationId}>{selected.isError ? '所选投递读取失败，请重试或重新选择' : '正在读取所选投递'}</option>}
        {choices.map((item) => <option key={item.id} value={item.id}>{item.company_name} · {item.job_title}</option>)}
      </select></label>
      {allowInterview && <label>关联面试轮次（选填）<select value={interviewId} onChange={(event) => onInterview(event.target.value)} disabled={!applicationId}>
        <option value="">不关联轮次</option>
        {interviewId && !rounds.some((item) => item.id === interviewId) && <option value={interviewId}>{selectedRound.isError ? '所选轮次读取失败，请重试或重新选择' : '正在读取所选轮次'}</option>}
        {rounds.map((round) => <option key={round.id} value={round.id} disabled={!includeEndedRounds && round.status !== 'PLANNED'}>
          {round.round_name}{round.status !== 'PLANNED' ? '（已结束）' : round.calendar_event_id ? '（已有预约）' : ''}
        </option>)}
      </select></label>}
    </div>
    {(applications.isFetching || (applicationId && interviews.isFetching)) && <p className="field-hint" role="status">正在读取关联记录…</p>}
    <ErrorNotice error={applications.error || selected.error || interviews.error || selectedRound.error} onRetry={() => {
      if (applications.isError) void applications.refetch()
      if (selected.isError && applicationId) void selected.refetch()
      if (interviews.isError && applicationId && allowInterview) void interviews.refetch()
      if (selectedRound.isError && applicationId && interviewId && allowInterview) void selectedRound.refetch()
    }} />
    {applications.hasNextPage && <button className="text-button" type="button" disabled={applications.isFetchingNextPage}
      onClick={() => { void applications.fetchNextPage() }}>加载更多投递</button>}
    {interviews.hasNextPage && <button className="text-button" type="button" disabled={interviews.isFetchingNextPage}
      onClick={() => { void interviews.fetchNextPage() }}>加载更多轮次</button>}
    {selectedRound.data?.calendar_event_id && <Link className="back-link" to={`/calendar?event=${selectedRound.data.calendar_event_id}`}>查看该轮次的当前预约</Link>}
  </div>
}

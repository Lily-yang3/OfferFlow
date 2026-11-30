import type { Application, User } from '../api/client'

export const user: User = {
  id: '11111111-1111-4111-8111-111111111111',
  username: 'demo-a', display_name: '合成账号 A', time_zone: 'UTC',
}
export const application: Application = {
  id: '22222222-2222-4222-8222-222222222222',
  company_name: '合成星桥公司', job_title: '后端开发实习生', source: '合成校招', notes: null,
  stage: 'SAVED', version: 0, material_revision: 1,
  created_at: '2026-01-01T12:00:00Z', updated_at: '2026-01-01T12:00:00Z',
  follow_up_date: null,
}
export function apiError(status: number, code: string, message: string) {
  return Response.json({
    code, message, request_id: '33333333-3333-4333-8333-333333333333', retryable: false, details: {},
  }, { status })
}

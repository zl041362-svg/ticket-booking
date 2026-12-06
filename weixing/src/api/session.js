import { SESSION_CODE } from '../config/index.js'
import { sessionPath } from '../../../shared/session-contract.mjs'
import { request } from './request.js'

export function fetchSession(code = SESSION_CODE) {
  return request(sessionPath(code))
}

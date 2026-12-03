// Core: roles and their maximum permissions. A flavor or a person can take
// permissions away from an agent (persona `deny`), never add one. There is no
// `allow` field anywhere on purpose.

export const PERMISSIONS = [
  'chat', // answer in words
  'read_agenda', // read today's tasks and drafts
  'add_task', // add a task (no sending)
  'draft_message', // write a draft that waits for the owner's yes (never sends)
  'hand_off', // hand a job to the main aos agent on the PC (it keeps its own approval rules)
  'phone', // run the owner's phone: calls (his plain request, or his yes when unclear), music, alarms, timers, apps, torch
] as const

export type Permission = (typeof PERMISSIONS)[number]

export const ROLES = ['operator', 'buddy', 'scout', 'listener'] as const
export type Role = (typeof ROLES)[number]

// The most each role may ever do. Sending is not in this list at all: in aos
// only the owner's yes sends, through the database gate (guard_approval).
export const ROLE_PERMISSIONS: Readonly<Record<Role, readonly Permission[]>> = {
  operator: ['chat', 'read_agenda', 'add_task', 'draft_message', 'hand_off', 'phone'],
  buddy: ['chat', 'read_agenda', 'add_task', 'hand_off'],
  scout: ['chat'],
  listener: [], // hears, decides who, wakes; cannot act or talk
}

export function isPermission(x: string): x is Permission {
  return (PERMISSIONS as readonly string[]).includes(x)
}

export function isRole(x: string): x is Role {
  return (ROLES as readonly string[]).includes(x)
}

/** Role maximum minus denies. The result is always a subset of the role's maximum. */
export function effectivePermissions(role: Role, deny: readonly Permission[]): Permission[] {
  return ROLE_PERMISSIONS[role].filter((p) => !deny.includes(p))
}

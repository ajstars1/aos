import { describe, expect, it } from 'bun:test'
import { mkdtempSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { castSettings, settingOf } from '../voice/settings'
import { phoneDeclarations } from '../voice/phone'

describe('cast settings', () => {
  it('reads only the exact approval shape', () => {
    expect(settingOf({ channel: 'aos-cast', draft: 'SETTING calls=on\nAsked by voice' })).toEqual({ key: 'calls', on: true })
    expect(settingOf({ channel: 'aos-cast', draft: 'SETTING calls=off' })).toEqual({ key: 'calls', on: false })
    expect(settingOf({ channel: 'gmail', draft: 'SETTING calls=on' })).toBeNull()
    expect(settingOf({ channel: 'aos-cast', draft: 'please SETTING calls=on' })).toBeNull()
  })
  it('defaults to calls off and keeps what his tap set', () => {
    const s = castSettings(join(mkdtempSync(join(tmpdir(), 'cast-')), 'x', 'settings.json'))
    expect(s.get().calls).toBe(false)
    s.set({ calls: true })
    expect(s.get().calls).toBe(true)
  })
  it('offers phone_call only when calls are on', () => {
    expect(phoneDeclarations(['phone'], 'phone').map((d) => d.name)).not.toContain('phone_call')
    expect(phoneDeclarations(['phone'], 'phone', true).map((d) => d.name)).toContain('phone_call')
  })
})

import { needsAos } from '../core/router'
describe('routing: voices talk, aos works', () => {
  it('sends work to aos and keeps small talk and trivial device things', () => {
    expect(needsAos('check if calls are on')).toBe(true)
    expect(needsAos('send the proposal to the client')).toBe(true)
    expect(needsAos('what is the time')).toBe(false)
    expect(needsAos('set a timer for 5 minutes')).toBe(false)
    expect(needsAos('how are you')).toBe(false)
  })
})

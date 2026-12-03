import { describe, expect, it } from 'bun:test'
import { aosHand, waitingOnQuestion } from '../voice/hand'

const make = (screen: string | null, dm: Array<{ at: number; text: string; bot: boolean }> = []) => {
  const typed: string[] = []
  let t = 1000
  const h = aosHand({ dmChannel: '123', screen: () => screen, type: async (x) => { typed.push(x) }, dm: async () => dm, now: () => t })
  return { h, typed, tick: (n: number) => { t += n } }
}

describe('aos hand-off', () => {
  it('types his request into aos with the approval rules', async () => {
    const { h, typed } = make('> ')
    expect(await h.run('aos_ask', { request: 'turn calls on' }, false)).toContain('Handed to aos')
    expect(typed[0]).toContain('"turn calls on"')
    expect(typed[0]).toContain('never ask him to type yes in Discord')
  })
  it('never hands over typed or test text', async () => {
    const { h, typed } = make('> ')
    expect(await h.run('aos_ask', { request: 'x' }, true)).toContain('NOT SENT')
    expect(typed).toEqual([])
  })
  it('does not type over an open question or into a stopped session', async () => {
    expect(waitingOnQuestion('Do you want to proceed?\n❯ 1. Yes')).toBe(true)
    expect(await make('Do you want to proceed?\n❯ 1. Yes').h.run('aos_ask', { request: 'x' }, false)).toContain('question open')
    expect(await make(null).h.run('aos_ask', { request: 'x' }, false)).toContain('not running')
  })
  it('reads back only marked aos answers after the ask', async () => {
    const dm = [{ at: 5000, text: '↩️ Calls are back on.', bot: true }, { at: 5000, text: 'hi', bot: true }, { at: 10, text: '↩️ old', bot: true }]
    const { h } = make('> ', dm)
    await h.run('aos_ask', { request: 'x' }, false)
    expect(await h.run('aos_said', {}, false)).toBe('aos answered: Calls are back on.')
  })
})

import { unbackedClaim } from '../voice/claims'
describe('claim check', () => {
  it('catches "passed it to aos" with no hand-off result', () => {
    expect(unbackedClaim('Yes, I passed your request to AOS, we are waiting on them.', ['aos_said {}: NOTHING HANDED'])).toContain('CORRECTION')
    expect(unbackedClaim('Yes, I passed your request to AOS.', ['Handed to aos. Tell him...'])).toBeNull()
  })
  it('catches "calling" unless phone_call returned Calling', () => {
    expect(unbackedClaim('Calling Riya now.', ['phone_call {"name":"riya"}: NOT CALLED YET. Found Riya. ... returns "Calling"'])).toContain('CORRECTION')
    expect(unbackedClaim('Calling Riya now.', ['tap Call: Calling Riya.'])).toBeNull()
    expect(unbackedClaim('Alarm set for 7.', [])).toBeNull()
  })
})

describe('claim check: calls setting and asking before looking up', () => {
  it('needs the real state for "calls are on"', () => {
    expect(unbackedClaim('Your call access is now active again.', [])).toContain('CORRECTION')
    expect(unbackedClaim('Your call access is now active again.', ['approval #165 approved by tap: Calls are on now.'])).toBeNull()
  })
  it('needs phone_call before "should I place the call now?"', () => {
    expect(unbackedClaim('Should I place the call now?', [])).toContain('phone_call first')
    expect(unbackedClaim('Calling Riya, ok?', ['phone_call {}: NOT CALLED YET. Found Riya. Ask him...'])).toBeNull()
  })
})

describe('hand-off survives a restart', () => {
  it('keeps the pending ask in its file and reads each answer once', async () => {
    const { mkdtempSync } = await import('node:fs')
    const { tmpdir } = await import('node:os')
    const { join } = await import('node:path')
    const file = join(mkdtempSync(join(tmpdir(), 'hand-')), 'hand.json')
    let t = 1000
    const dm: Array<{ at: number; text: string; bot: boolean }> = []
    const mk = () => aosHand({ dmChannel: '1', stateFile: file, screen: () => '> ', type: async () => {}, dm: async () => dm, now: () => t })
    await mk().run('aos_ask', { request: 'send the pdf' }, false, 'operator')
    dm.push({ at: 5000, text: '↩️ Sent it.', bot: true })
    t = 6000
    const after = mk() // a new bridge process
    expect(await after.unread()).toEqual({ agent: 'operator', text: 'Sent it.' })
    expect(await after.unread()).toBeNull()
  })
})

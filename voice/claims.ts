// A check on what an agent just said against the tool results of its conversation. Live audio is
// already spoken when its transcript arrives, so this can't stop the words; it catches the claim, logs
// it, and gives the phone a correction to send so the agent takes it back in its next breath.

const CLAIMS: Array<{ said: RegExp; backed: RegExp; what: string }> = [
  {
    what: 'that aos has the job',
    said: /\b(pass|passed|hand|handed|sent|send|gave|given|forward|forwarded|told|bata|bhej)\w*\b[^.?!]{0,50}\baos\b|\baos\b[^.?!]{0,40}\b(has it|is on it|working on|is handling|will (sort|handle|fix)|ko (bata|bhej|de) (diya|di))/i,
    backed: /(^|: )Handed to aos/,
  },
  {
    what: 'that a call is going out',
    said: /\b(calling|connecting|dialing|dialling|ringing|call (?:kar|laga) (?:raha|diya))\b/i,
    backed: /(^|: )Calling \S/,
  },
]

/** Returns a correction for the agent when it claimed an action no tool result backs, else null. */
export function unbackedClaim(said: string, results: readonly string[]): string | null {
  for (const c of CLAIMS) {
    if (!c.said.test(said)) continue
    if (results.some((r) => c.backed.test(r))) continue
    return `CORRECTION: you just told him ${c.what}, but no tool returned that in this conversation, so it did not happen. Tell him plainly in one short sentence that it has not happened yet. If he wants it, call the tool now and report only what it returns.`
  }
  return null
}

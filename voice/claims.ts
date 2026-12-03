// A check on what an agent just said against the tool results of its conversation. Live audio is
// already spoken when its transcript arrives, so this can't stop the words; it catches the claim, logs
// it, and gives the phone a correction to send so the agent takes it back in its next breath.

const CLAIMS: Array<{ said: RegExp; backed: RegExp; what: string; statements?: boolean }> = [
  {
    what: 'that aos has the job',
    said: /\b(pass|passed|hand|handed|sent|send|gave|given|forward|forwarded|told|bata|bhej)\w*\b[^.?!]{0,50}\baos\b|\baos\b[^.?!]{0,40}\b(has it|is on it|working on|is handling|will (sort|handle|fix)|ko (bata|bhej|de) (diya|di))/i,
    backed: /(^|: )Handed to aos/,
  },
  {
    what: 'that phone calls are switched on',
    said: /\b(calls?|calling|call access)\b[^.?!]{0,30}\b(on|active|enabled|working|allowed)\b(?! (?:the|a|an) )/i,
    backed: /Calls are on now/,
  },
  {
    what: 'that you are ready to call someone (you must call phone_call first: it finds the contact and gives you the question to ask)',
    said: /\b(should i (?:place the |make the )?call|shall i call|calling [A-Z][a-z]+, ok|place the call now)\b/i,
    backed: /(^|: )NOT CALLED YET\. Found/,
  },
  {
    what: 'that a call is going out',
    statements: true, // "calling Riya, ok?" is the question, not a claim
    said: /\b(calling|connecting|dialing|dialling|ringing|call (?:kar|laga) (?:raha|diya))\b/i,
    backed: /(^|: )Calling \S/,
  },
]

/** Returns a correction for the agent when it claimed an action no tool result backs, else null. */
export function unbackedClaim(said: string, results: readonly string[]): string | null {
  for (const c of CLAIMS) {
    if (!c.said.test(c.statements ? said.replace(/[^.?!]*\?/g, ' ') : said)) continue
    if (results.some((r) => c.backed.test(r))) continue
    return `CORRECTION: you just told him ${c.what}, but no tool returned that in this conversation, so it did not happen. Tell him plainly in one short sentence that it has not happened yet. If he wants it, call the tool now and report only what it returns.`
  }
  return null
}

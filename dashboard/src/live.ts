import { API_URL } from './api'
import { getAccessToken } from './session'

// Reads the server's live stream (Server-Sent Events) with fetch rather than EventSource: EventSource cannot send the
// Authorization header. Calls onEvent for each "payment" message and reconnects with a growing pause if the stream drops.
// Returns a function that stops it. The messages only say "something changed": the page then reloads through the normal API.
export function watchLive(onEvent: (event: { type: string; paymentId: string; status: string }) => void, onState: (open: boolean) => void) {
  const stop = new AbortController()
  let pause = 1000

  async function run() {
    while (!stop.signal.aborted) {
      try {
        const token = getAccessToken()
        const response = await fetch(`${API_URL}/api/v1/live`, {
          headers: { Accept: 'text/event-stream', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
          signal: stop.signal,
        })
        if (!response.ok || !response.body) throw new Error(`live stream ${response.status}`)
        onState(true)
        pause = 1000
        const reader = response.body.pipeThrough(new TextDecoderStream()).getReader()
        let buffer = ''
        for (;;) {
          const { value, done } = await reader.read()
          if (done) break
          buffer += value
          let end: number
          // A message ends with a blank line.
          while ((end = buffer.indexOf('\n\n')) >= 0) {
            const message = buffer.slice(0, end)
            buffer = buffer.slice(end + 2)
            if (message.includes('event:payment')) {
              const data = message.split('\n').find((line) => line.startsWith('data:'))
              if (data) onEvent(JSON.parse(data.slice(5).trim()))
            }
          }
        }
      } catch {
        // dropped, refused or aborted: fall through to the pause (an abort ends the loop)
      }
      onState(false)
      if (stop.signal.aborted) return
      await new Promise((resolve) => setTimeout(resolve, pause))
      pause = Math.min(pause * 2, 30000)
    }
  }

  void run()
  return () => stop.abort()
}

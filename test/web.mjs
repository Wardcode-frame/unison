// Runs web/index.html against a simulated host, network, clock drift and audio device.
// Usage: node test/web.mjs [page]
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const html = readFileSync(process.argv[2] ?? new URL('../web/index.html', import.meta.url), 'utf8')
const [maths, page] = [...html.matchAll(/<script>([^]*?)<\/script>/g)].map(m => m[1])
const { K, clock, heard, resample } = new Function(maths + ';return { K, clock, heard, resample }')()
const near = (a, b, tolerance, what) => assert(Math.abs(a - b) <= tolerance, `${what}: ${a}, expected ${b} ± ${tolerance}`)
assert(!/(src|href)=|@import|url\(/.test(html), 'page must not load anything')

// Clock: the quickest ping wins, and a jump in either clock discards the old pings.
{
  const w = []
  clock(w, 0, 1030, 40)
  assert.equal(clock(w, 100, 1101, 102), 1000)
  assert.equal(clock(w, 200, 1250, 280), 1000)
  assert.equal(clock(w, 300, 9340, 380), 9000)
}

// Output latency: Chrome's timestamp has it, other browsers' lack it, a bad one is ignored.
assert.equal(heard(1, 5000, { contextTime: .9, performanceTime: 4990 }, 80, true), 4090)
assert.equal(heard(1, 5000, { contextTime: 1, performanceTime: 5000 }, 80, false), 4080)
assert.equal(heard(1, 5000, { contextTime: 0, performanceTime: 0 }, 80, true), 4080)
assert.equal(heard(1, 5000, {}, 80, false), 4080)

// Resampler: exact when aligned, within 0.1 % at 1 kHz and 1 % at 15 kHz when not.
for (const [hz, p, v, tolerance] of [[1000, K, 1, 1e-6], [1000, K, 1.003, 1e-3], [15000, K + .5, 48 / 44.1, 1e-2]]) {
  const wave = i => Math.sin(2 * Math.PI * hz * i / 48000)
  const x = Float32Array.from({ length: 4000 }, (_, i) => i % 2 ? -wave(i >> 1) : wave(i >> 1))
  const left = new Float32Array(1500), right = new Float32Array(1500)
  resample(x, p, v, left, right)
  left.forEach((l, i) => { near(l, wave(p + i * v), tolerance, `${hz} Hz`); near(right[i], -l, 1e-6, 'right') })
}

// The whole page. All times are ms; `wall` is the host's clock.
function simulate({ rate, latency, chrome, drift, audioDrift, seconds, script = () => { } }) {
  let wall = 0, seed = 1, socket, audio, tick
  const queue = [], sockets = [], sent = [], elements = {}
  const random = () => (seed = seed * 48271 % 2147483647) / 2147483647
  const at = (time, run) => queue.push({ time, run })
  const perf = () => (wall + 12345) * (1 + drift)
  const element = id => elements[id] ??= { value: '100', textContent: '' }
  const param = () => {
    const events = []
    return {
      events, value: 1,
      setValueAtTime: (v, t) => events.push({ t, v }),
      linearRampToValueAtTime: (v, t) => events.push({ t, v, ramp: true }),
      cancelScheduledValues: t => events.splice(0, Infinity, ...events.filter(e => e.t < t)),
      setTargetAtTime(v) { this.value = v }
    }
  }
  class AudioContext {
    sampleRate = rate
    state = 'suspended'
    params = []
    sources = []
    outputLatency = latency / 1e3
    constructor() { audio = this; this.born = wall }
    exact() { return (wall - this.born) * (1 + audioDrift) / 1e3 }
    get currentTime() { return Math.floor(this.exact() * rate / 512) * 512 / rate }
    getOutputTimestamp() {
      return { contextTime: this.exact() - (chrome ? latency / 1e3 : 0), performanceTime: perf() + random() - .5 }
    }
    resume() { this.state = 'running'; at(wall, () => this.onstatechange()) }
    close() { this.state = 'closed' }
    createGain() { const gain = param(); this.params.push(gain); return { gain, connect() { }, disconnect() { gain.off = true } } }
    createBuffer(_, length) { const data = [new Float32Array(length), new Float32Array(length)]; return { getChannelData: c => data[c] } }
    createBufferSource() {
      const ctx = this
      return { connect(node) { this.to = node.gain }, start(when) { assert(when >= ctx.exact(), 'scheduled in the past'); ctx.sources.push([when * rate, this.buffer.getChannelData(0), this.buffer.getChannelData(1), this.to]) } }
    }
  }
  class WebSocket {
    readyState = 0
    constructor(url) { this.url = url; socket = this; sockets.push(this); at(wall + 5, () => { this.readyState = 1; this.onopen(); host.open(this) }) }
    close() { this.readyState = 3 }
    drop() { this.readyState = 3; this.onclose?.() }
    host(data) { at(wall + 2 + 10 * random() ** 2, () => this.onmessage?.({ data })) }
    send(m) {
      sent.push(m)
      const [type, t0] = m.split(' ')
      if (type == 'p' && !host.dead) at(wall + 2 + 10 * random() ** 2, () => this.host(`P ${t0} ${wall}`))
    }
  }
  const location = { host: 'h:4747', hash: '#key' }
  const host = { open: s => s.host('s ok'), mute: () => false, delay: () => 0 }
  new Function('document', 'performance', 'navigator', 'location', 'WebSocket', 'AudioContext', 'setInterval', 'setTimeout', 'history', 'localStorage', maths + page)(
    { getElementById: element }, { now: perf }, { userAgent: chrome ? 'Android Chrome/1' : 'iPhone' }, location,
    WebSocket, AudioContext, run => { tick = run }, (run, ms) => at(wall + ms, run),
    { replaceState: (_, __, hash) => { location.hash = hash } }, {})
  for (let t = 0; t < seconds * 1e3; t += 250) at(t, () => tick())
  const start = 1000.4 // when packet 0 is heard
  for (let seq = 0; seq * 20 < seconds * 1e3; seq++) {
    const packet = new ArrayBuffer(16 + 960 * 4), head = new DataView(packet), pcm = new Int16Array(packet, 16)
    head.setUint8(0, 1)
    head.setUint16(2, 960, true)
    head.setUint32(4, seq, true)
    head.setFloat64(8, start + seq * 20, true)
    for (let i = 0; i < 960; i++) {
      pcm[2 * i] = 16384 * Math.sin(2 * Math.PI * i / 48) // left: a 1 kHz tone, to hear clicks
      pcm[2 * i + 1] = (seq % 50 * 960 + i) / 48000 * 32768 // right: the time within the second (unreadable just as it wraps)
    }
    const send = () => socket?.readyState == 1 && !host.mute(seq) && socket.host(packet)
    at(start + seq * 20 - 700, () => host.delay(seq) ? at(wall + host.delay(seq), send) : send())
  }
  script({ at, host, element, sent, sockets, audio: () => audio })
  at(1, () => element('btn').onclick())
  while (queue.length) {
    let next = 0
    for (let i = 1; i < queue.length; i++) if (queue[i].time < queue[next].time) next = i
    const { time, run } = queue.splice(next, 1)[0]
    wall = Math.max(wall, time)
    run()
  }

  // What the speaker plays: every source, times the fade.
  const out = new Float32Array(Math.ceil(seconds * rate) + rate), times = new Float32Array(out.length)
  const used = new Uint8Array(out.length)
  for (const [from, data, right, fade] of audio.sources) {
    if (fade.off) continue
    near(from, Math.round(from), 1e-4, 'source starts on a frame')
    data.forEach((v, i) => { const n = Math.round(from) + i; assert(!used[n]++, 'sources overlap'); out[n] = v; times[n] = right[i] })
  }
  const events = audio.params.at(-1).events // the fade in use
  for (let n = 0, e = -1; n < out.length; n++) {
    while (events[e + 1]?.t <= n / rate) e++
    const a = events[e], b = events[e + 1]
    out[n] *= !a ? 1 : b?.ramp ? a.v + (b.v - a.v) * (n / rate - a.t) / (b.t - a.t) : a.v
  }
  // Sync error in ms at a host time: what is heard then, minus what should be. Positive is late.
  const error = time => {
    const n = Math.round((time - audio.born - latency) * (1 + audioDrift) * rate / 1e3)
    assert(used[n], `silent at ${time}`)
    const late = ((time - start) / 1e3 - times[n]) % 1
    return (late > .5 ? late - 1 : late) * 1e3
  }
  const click = out.reduce((max, v, i) => i > 1 ? Math.max(max, Math.abs(v - 2 * out[i - 1] + out[i - 2])) : 0, 0)
  return { error, click, sent, sockets, used, element, audio }
}

// A 0.5 peak 1 kHz tone bends by at most 0.5 (2 pi 1000 / rate)^2 per frame. A click bends far more.
const smooth = (r, rate) => assert(r.click < .5 * (2 * Math.PI * 1000 / rate) ** 2 * 1.5, `click of ${r.click}`)

// Steady play with drifting clocks: Chrome at 48 kHz, Safari at 44.1 kHz.
for (const options of [
  { rate: 48000, latency: 40, chrome: true, drift: 1e-4, audioDrift: -1e-4 },
  { rate: 44100, latency: 180, chrome: false, drift: -5e-5, audioDrift: 1e-4 }]) {
  const r = simulate({ ...options, seconds: 12 })
  for (let t = 9050; t < 12000; t += 100) near(r.error(t), 0, 1.5, 'sync error')
  const first = r.used.indexOf(1), final = r.used.lastIndexOf(1)
  assert(r.used.subarray(first, final).every(Boolean), 'gap in steady play')
  smooth(r, options.rate)
  assert.match(r.sockets[0].url, /^ws:\/\/h:4747\/ws\?k=key&n=\w+%20\d\d&i=[a-z0-9]+$/)
  const errors = r.sent.filter(m => /^e -?\d+\.\d$/.test(m)).length
  assert(errors > 8 && errors < 13, `${errors} error reports`)
}

// Without clock replies nothing can play: never claim otherwise, and try a new connection.
{
  const seen = new Set()
  const r = simulate({
    rate: 48000, latency: 20, chrome: true, drift: 0, audioDrift: 0, seconds: 12,
    script({ at, host, element }) {
      host.dead = true
      for (let t = 500; t < 11000; t += 100) at(t, () => seen.add(element('msg').textContent.split(/[ .…]/)[0]))
    }
  })
  assert(!seen.has('Playing') && seen.has('Reconnecting'), `claimed ${[...seen]}`)
  assert(r.sockets.length > 1, 'never reconnected')
}

// Lost packets, late packets, a dropped link, a dead link, trim, volume, waiting and removal.
{
  const seen = []
  const r = simulate({
    rate: 48000, latency: 20, chrome: true, drift: 0, audioDrift: 0, seconds: 16,
    script({ at, host, element, sockets, audio }) {
      const note = () => seen.push(element('msg').textContent)
      host.open = s => s.host('s wait')
      host.mute = seq => seq > 200 && seq < 203 || seq > 250 && seq < 300
      host.delay = seq => seq > 450 && seq < 500 ? 700 : 0
      at(500, () => { note(); assert.equal(sockets.length, 1); host.open = s => s.host('s ok'); sockets[0].host('k new'); sockets[0].host('s ok') })
      at(600, () => { note(); sockets[0].host('v 50') })
      at(700, () => { near(audio().params[0].value, .25, 1e-9, 'gain'); element('vol').value = '80'; element('vol').oninput() })
      at(7000, () => { sockets[0].drop(); note() })
      at(8500, () => sockets[1].host('d -100'))
      at(9000, () => { note(); assert.equal(sockets.length, 2); host.dead = true })
      at(13500, () => sockets[1].host('d 100'))
      at(15000, () => { note(); assert.equal(sockets.length, 3); host.dead = false; sockets.at(-1).host('s no') })
      at(15900, () => { note(); assert.equal(sockets.length, 3); assert.equal(element('btn').textContent, 'Start') })
    }
  })
  assert.deepEqual(seen.map(s => s.split(/[ .…]/)[0]), ['On', 'Syncing', 'Reconnecting', 'Playing', 'Syncing', 'Removed'])
  assert(r.sent.includes('v 80'))
  assert.match(r.sockets[1].url, /k=new&/)
  for (const [t, trim] of [[4900, 0], [5500, 0], [7400, 0], [9900, -100], [11500, -100], [14400, 100]]) near(r.error(t), trim, 1.5, `sync error at ${t}`)
  smooth(r, 48000)
}
// The device pauses the page: Resume drops what was queued and comes back in sync.
{
  const r = simulate({
    rate: 48000, latency: 20, chrome: false, drift: 0, audioDrift: 0, seconds: 5,
    script({ at, element, sockets, audio }) {
      at(2000, () => { audio().state = 'interrupted'; audio().onstatechange(); sockets[0].drop() })
      at(3000, () => { assert.equal(element('btn').textContent, 'Resume'); element('btn').onclick() })
      at(4000, () => assert.equal(element('btn').textContent, 'Stop'))
    }
  })
  assert(r.used.indexOf(1) > 3000 * 48, 'queued audio played after the pause')
  near(r.error(4500), 0, 1.5, 'sync error after a pause')
  smooth(r, 48000)
}
console.log('web: clock, latency, resampler, sync, gaps, reconnect, pause and states OK')

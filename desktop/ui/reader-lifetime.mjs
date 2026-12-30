const frame = () => new Promise((resolve) => requestAnimationFrame(resolve))
const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

// A window resize can reach Foliate's paginator while the iframe is switching
// from about:blank to the chapter. Its load handler measures the current size
// and does the initial layout itself. Only defer renders without a document.
export async function loadReaderSource(view) {
  const { renderer } = view
  const render = renderer.render
  const own = Object.hasOwn(renderer, 'render')
  renderer.render = function (...args) {
    if (!this.getContents()[0]?.doc?.body) return
    return render.apply(this, args)
  }
  try {
    return await view.goTo('source')
  } finally {
    if (own) renderer.render = render
    else delete renderer.render
  }
}

// Foliate's current paginator keeps asynchronous work after setStyles returns:
// a parent-window frame for its background, document.fonts.ready for expand(),
// and a 250 ms trailing scroll handler. Destroying the iframe first invalidates
// their private view. Retire the publication immediately, then drain its own
// callbacks before calling close(). The next publication can mount meanwhile.
export function readerLifetime(view, nextFrame = frame, delay = wait) {
  const pending = new Set()
  let retiring
  function track(work) {
    const task = Promise.resolve(work)
    pending.add(task)
    return task.finally(() => pending.delete(task))
  }
  async function release() {
    if (!view.renderer && !pending.size) {
      view.remove()
      return
    }
    view.inert = true
    view.setAttribute('aria-hidden', 'true')
    Object.assign(view.style, {
      position: 'absolute',
      inset: '0',
      visibility: 'hidden',
      pointerEvents: 'none',
    })
    await Promise.allSettled([...pending])
    const renderer = view.renderer
    if (!renderer) {
      view.remove()
      return
    }
    // A cancellation during open() may have registered a paginator but no
    // iframe yet. Its destroy() requires an initialized view. Load only our
    // local blank document; the retired load handler cannot attach any text.
    if (!renderer.getContents().length) await loadReaderSource(view)
    const doc = renderer.getContents()[0]?.doc
    doc?.getSelection()?.removeAllRanges()
    let scrolls = 0
    const changed = () => scrolls++
    renderer.addEventListener('scroll', changed)
    try {
      await doc?.fonts?.ready
      await nextFrame()
      if (renderer.scrolled) {
        let before
        do {
          before = scrolls
          await delay(270)
          await nextFrame()
        } while (before !== scrolls)
      }
      view.close()
    } finally {
      renderer.removeEventListener('scroll', changed)
      view.remove()
    }
  }
  return { track, close: () => (retiring ??= release()) }
}

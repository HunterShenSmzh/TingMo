// Only local, static markup is passed in. Book content is inserted as text.
export function textButton(text, onClick) {
  const button = document.createElement('button')
  button.type = 'button'
  button.textContent = text
  button.onclick = onClick
  return button
}

export function panel(title, markup, action = '保存') {
  const el = document.createElement('dialog')
  el.className = 'tmPanel'
  el.innerHTML =
    '<form><header class="lineup"><h2></h2><button type="button" class="dismiss" aria-label="关闭">×</button></header><div class="panelBody">' +
    markup +
    '</div><p role="alert" class="panelError" hidden></p><footer class="lineup"><button type="button" class="dismiss cancelPanel">取消</button><button class="primary submit"></button></footer></form>'
  const get = (s) => el.querySelector(s)
  get('h2').textContent = title
  get('.submit').textContent = action
  get('footer').hidden = !action
  const error = (message) => {
    get('.panelError').textContent = message
    get('.panelError').hidden = !message
  }
  const close = () => el.close()
  for (const btn of el.querySelectorAll('.dismiss')) btn.onclick = close
  el.addEventListener('close', () => el.remove())
  const form = get('form')
  const busy = (on) => {
    form.inert = on
    el.oncancel = on ? (e) => e.preventDefault() : null
  }
  form.onsubmit = (e) => e.preventDefault()
  function submit(fn) {
    form.onsubmit = async (e) => {
      e.preventDefault()
      if (form.inert) return
      error('')
      busy(true)
      try {
        if ((await fn(Object.fromEntries(new FormData(form, e.submitter)))) !== false) close()
      } catch (e) {
        error(e.message)
      } finally {
        busy(false)
      }
    }
  }
  document.querySelector('#tm-afterglow').append(el)
  el.showModal()
  return { get, el, submit, error, busy, close }
}

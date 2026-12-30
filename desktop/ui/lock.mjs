const control = document.querySelector('button')
const status = document.querySelector('.status')
control.onclick = async () => {
  status.textContent = '请在系统窗口完成身份验证'
  control.disabled = true
  try {
    const error = await window.lockScreen.unlock()
    if (error) status.textContent = error
  } catch {
    status.textContent = '无法完成验证，请稍后重试。'
  } finally {
    control.disabled = false
    control.focus()
  }
}
window.lockScreen.onExit(() => {
  status.textContent = '正在退出。若有未完成的任务或修改，请先解锁处理。'
})

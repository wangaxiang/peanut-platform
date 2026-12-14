export function replaceHashParams(changes) {
  const [path, search] = location.hash.split('?')
  const params = new URLSearchParams(search)
  for (const [key, value] of Object.entries(changes)) {
    if (value == null) params.delete(key)
    else params.set(key, value)
  }
  const hash = (path || '#/fields') + (params.size ? '?' + params : '')
  if (hash === location.hash) return
  const oldURL = location.href
  history.replaceState(history.state, '', location.pathname + location.search + hash)
  window.dispatchEvent(new HashChangeEvent('hashchange', { oldURL, newURL: location.href }))
}

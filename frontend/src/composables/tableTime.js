const shanghaiClock = new Intl.DateTimeFormat('en-GB', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
})

export function tableTime(value, now = new Date()) {
  if (value == null) return '—'
  const date = new Date(value)
  const current = new Date(now)
  if (!Number.isFinite(date.getTime()) || !Number.isFinite(current.getTime())) return '—'
  const parts = shanghaiClock.formatToParts(date)
  const { year, month, day, hour, minute } = Object.fromEntries(parts.map(({ type, value }) => [type, value]))
  const currentYear = shanghaiClock.formatToParts(current).find(({ type }) => type === 'year').value
  return (year === currentYear ? '' : year + '/') + month + '/' + day + ' ' + hour + ':' + minute
}

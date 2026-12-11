const shanghaiClock = new Intl.DateTimeFormat('en-GB', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
})

export function tableTime(value, now = new Date()) {
  const parts = shanghaiClock.formatToParts(new Date(value))
  const { year, month, day, hour, minute } = Object.fromEntries(parts.map(({ type, value }) => [type, value]))
  const currentYear = shanghaiClock.formatToParts(now).find(({ type }) => type === 'year').value
  return (year === currentYear ? '' : year + '/') + month + '/' + day + ' ' + hour + ':' + minute
}

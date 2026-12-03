export function soilMoistureStatus(value, capacity) {
  if (!Number.isFinite(value) || !Number.isFinite(capacity) || capacity <= 0) return null
  const relative = value / capacity * 100
  return {
    percent: Math.round(relative),
    label: relative < 60 ? '偏旱' : relative > 90 ? '偏湿' : '墒情适宜',
    tone: relative < 60 ? 'dry' : relative > 90 ? 'wet' : 'normal',
  }
}

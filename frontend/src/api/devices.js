import { client } from './client'
const root = '/patrol/devices'
const data = response => response.data.data
export const getDevices = params => client.get(root, { params }).then(data)
export const getDevice = id => client.get(root + `/${id}`).then(data)
export const getDeviceStats = () => client.get(root + '/stats').then(data)
export const createDevice = body => client.post(root, body).then(data)
export const updateDevice = (id, body) => client.put(root + `/${id}`, body).then(data)
export const changeDeviceStatus = (id, status) => client.put(root + `/${id}/status`, { status }).then(data)
export const reactivateDevice = id => client.post(root + `/${id}/reactivate`).then(data)
export const purgeDevice = id => client.delete(root + `/${id}/permanent`).then(data)
export const batchDeviceLifecycle = (deviceIds, action) => client.post(root + '/batch-lifecycle', { deviceIds, action }).then(data)
export const retireDevice = (id, unbindTasks = false) => client.post(root + `/${id}/retire`, { unbindTasks }).then(data)
export const getMaintenance = (id, page) => client.get(root + `/${id}/maintenance`, { params: { page, size: 10 } }).then(data)
export const createMaintenance = (id, body) => client.post(root + `/${id}/maintenance`, body).then(data)
export const completeInspection = id => client.post(root + `/${id}/maintenance/complete-inspection`).then(data)
export const updateMaintenance = (id, body) => client.put(`/patrol/maintenance/${id}`,body).then(data)

export const deviceTypes = { drone: '无人机', dock: '机库', sensor: '巡田传感器' }
export const deviceStatuses = { active: '启用', inactive: '停用', maintenance: '维护中', retired: '已退役' }

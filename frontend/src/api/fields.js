import { client } from './client'
const data = response => response.data.data

export const getFields = params => client.get('/fields', { params }).then(data)
export const getWeather = id => client.get(`/fields/${id}/weather`).then(data)
export const getMapMetrics = () => client.get('/fields/map-metrics').then(data)
export const getFieldSummary = id => client.get(`/fields/${id}/summary`).then(data)
export const searchPlaces = query => client.get('/fields/geocode', { params: { query } }).then(data)
export const lookupRegion = (longitude, latitude) =>
  client.get('/fields/geocode/reverse', { params: { longitude, latitude } }).then(response=>response.data)
export const getStats = () => client.get('/fields/stats').then(data)
export const getField = id => client.get(`/fields/${id}`).then(data)
export const createField = body => client.post('/fields', body).then(data)
export const updateField = (id, body) => client.put(`/fields/${id}`, body).then(data)
export const getEvents = (id, page = 0) =>
  client.get(`/fields/${id}/events`, { params: { page, size: 20 } }).then(data)
export const deleteField = id => client.delete(`/fields/${id}`).then(data)
export const updateEvent = (id, eventId, body) => client.put(`/fields/${id}/events/${eventId}`, body).then(data)
export const deleteEvent = (id, eventId) => client.delete(`/fields/${id}/events/${eventId}`).then(data)
export const createEvent = (id, body) => client.post(`/fields/${id}/events`, body).then(data)

export const getFieldStoryboard = (id, signal) => client.get(`/fields/${id}/storyboard`, { signal }).then(data)
export const getFieldEconomics = (params, signal) => client.get('/fields/economics', { params, signal }).then(data)
export const updateFieldEconomicsProfile = (id, body) => client.put(`/fields/${id}/economics-profile`, body).then(data)
export const getFieldYieldEvaluation = (id, signal) => client.get(`/fields/${id}/yield-evaluation`, { signal }).then(data)
export const submitFieldYieldCalibration = (id, body) => client.post(`/fields/${id}/yield-calibration`, body).then(data)

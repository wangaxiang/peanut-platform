import { client } from './client'
const data = response => response.data.data

export const askQuestion = (body, signal) => client.post('/knowledge/qa', body, { timeout: 295000, signal }).then(data)
export const getQuestionHistory = fieldId =>
  client.get('/knowledge/qa/history', { params: { fieldId: fieldId || undefined, page: 0, size: 20 } }).then(data)
const admin = token => token ? { 'X-Knowledge-Admin-Token': token } : {}
export const getChunks = (page, token, filters) =>
  client.get('/knowledge/chunks', { params: { ...filters, page, size: 20 }, headers: admin(token) }).then(data)
export const insertChunk = (body, token) => client.post('/knowledge/chunks', body, { headers: admin(token) }).then(data)
export const getCitation = id => client.get(`/knowledge/citations/${id}`).then(data)
export const updateChunk = (id, body, token) =>
  client.put(`/knowledge/chunks/${id}`, body, { headers: admin(token), timeout: 90000 }).then(data)
export const deleteChunk = (id, token) => client.delete(`/knowledge/chunks/${id}`, { headers: admin(token) }).then(data)
export const getDocuments = (page, token, keyword) =>
  client.get('/knowledge/documents', { params: { page, size: 20, keyword }, headers: admin(token) }).then(data)
export const getDocumentChunks = (id, page, token) =>
  client.get(`/knowledge/documents/${id}/chunks`, { params: { page, size: 20 }, headers: admin(token) }).then(data)
export const renameDocument = (id, title, token) =>
  client.put(`/knowledge/documents/${id}`, { title }, { headers: admin(token) }).then(data)
export const deleteDocument = (id, token) =>
  client.delete(`/knowledge/documents/${id}`, { headers: admin(token) }).then(data)
export function previewKnowledgeFile(file, tags, token, onUploadProgress) {
  const form = new FormData()
  form.append('file', file)
  for (const [key, value] of Object.entries(tags)) form.append(key, value)
  return client.post('/knowledge/imports', form, { headers: admin(token), timeout: 180000, onUploadProgress }).then(data)
}
export const previewKnowledgeInput = (input, token) =>
  client.post('/knowledge/imports', input, { headers: admin(token), timeout: 90000 }).then(data)
export const getKnowledgeImport = (id, token) =>
  client.get(`/knowledge/imports/${id}`, { headers: admin(token) }).then(data)
export const confirmKnowledgeImport = (id, overwrite, token) =>
  client.post(`/knowledge/imports/${id}/confirm`, { overwrite }, { headers: admin(token) }).then(data)
export const searchKnowledge = (body, token) =>
  client.post('/knowledge/retrieve', body, { headers: admin(token), timeout: 90000 }).then(data)
export const getReportPdf = url => client.get(url, { baseURL: '', responseType: 'blob' }).then(response => response.data)
export const generateGrowthReport = fieldId => client.get(`/reports/growth/${fieldId}`).then(data)

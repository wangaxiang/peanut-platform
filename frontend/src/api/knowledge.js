import { client } from './client'
import { useAuthStore } from '../stores/auth'
const data = response => response.data.data

export const askQuestion = (body, signal) => client.post('/knowledge/qa', body, { timeout: 610000, signal }).then(data)
export const getQuestionHistory = (fieldId, keyword, page=0, sessionId) =>
  client.get('/knowledge/qa/history', { params: { fieldId, keyword, page, size: 20, sessionId, grouped:!sessionId, unlinked:fieldId==null } }).then(data)
export const deleteQuestionHistory = id => client.delete(`/knowledge/qa/history/${id}`).then(data)

export const streamQuestion = (body, signal, onEvent) =>
  streamEvents('/api/knowledge/qa/stream', body, signal, onEvent)

export async function streamEvents(url, body, signal, onEvent) {
  const auth=useAuthStore()
  const send=()=>fetch(url,{
    method:'POST',signal,headers:{'Content-Type':'application/json',Accept:'text/event-stream',
      ...(auth.accessToken?{Authorization:'Bearer '+auth.accessToken}:{})},body:JSON.stringify(body),
  })
  const token=auth.accessToken
  let response=await send()
  if(response.status===401&&auth.enabled&&token) {
    if(auth.accessToken===token) await auth.refresh()
    if(auth.accessToken) response=await send()
  }
  if(!response.ok) {
    const error=await response.json().catch(()=>null)
    throw new Error(error?.msg??'无法启动问答，请稍后重试')
  }
  const reader=response.body.getReader()
  const decoder=new TextDecoder()
  let buffer=''
  try {
    while(true) {
      const {value,done}=await reader.read()
      if(done) throw new Error('问答流提前结束，可以重新提问')
      buffer+=decoder.decode(value,{stream:true})
      let separator
      while((separator=/\r?\n\r?\n/.exec(buffer))) {
        const frame=buffer.slice(0,separator.index).split(/\r?\n/)
        buffer=buffer.slice(separator.index+separator[0].length)
        const type=frame.find(line=>line.startsWith('event:'))?.slice(6).trim()
        const payload=frame.filter(line=>line.startsWith('data:')).map(line=>line.slice(5).trimStart()).join('\n')
        if(!type || !payload) continue
        const event=JSON.parse(payload)
        if(type==='error') throw new Error(event.message)
        if(type==='done') return event
        onEvent(type,event)
      }
    }
  } finally {
    await reader.cancel().catch(()=>{})
    reader.releaseLock()
  }
}
const admin = token => token ? { 'X-Knowledge-Admin-Token': token } : {}
export const getChunks = (page, token, filters) =>
  client.get('/knowledge/chunks', { params: { ...filters, page, size: 20 }, headers: admin(token) }).then(data)
export const insertChunk = (body, token) => client.post('/knowledge/chunks', body, { headers: admin(token) }).then(data)
export const getCitation = id => client.get(`/knowledge/citations/${id}`).then(data)
export const updateChunk = (id, body, token) =>
  client.put(`/knowledge/chunks/${id}`, body, { headers: admin(token), timeout: 90000 }).then(data)
export const setChunkEnabled = (id, enabled, token) =>
  client.put(`/knowledge/chunks/${id}/enabled`,{enabled},{headers:admin(token)}).then(data)
export const reembedChunk = (id,token) =>
  client.post(`/knowledge/chunks/${id}/reembed`,null,{headers:admin(token),timeout:90000}).then(data)
export const deleteChunk = (id, token) => client.delete(`/knowledge/chunks/${id}`, { headers: admin(token) }).then(data)
export const getDocuments = (page, token, filters) =>
  client.get('/knowledge/documents', { params: { page, size: 20, ...filters }, headers: admin(token) }).then(data)
export const deleteDocuments = (ids,token) =>
  client.post('/knowledge/documents/batch-delete',{ids},{headers:admin(token)}).then(data)
export const getCitedDocument = (id,page) =>
  client.get(`/knowledge/citations/documents/${id}`,{params:{page,size:20}}).then(data)
export const getDocumentChunks = (id, page, token, filters) =>
  client.get(`/knowledge/documents/${id}/chunks`, { params: {...filters, page, size: 20 }, headers: admin(token) }).then(data)
export const setDocumentEnabled = (id, enabled, token) =>
  client.put(`/knowledge/documents/${id}/enabled`,{enabled},{headers:admin(token)}).then(data)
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
export const getKnowledgeImport = (id, token, signal) =>
  client.get(`/knowledge/imports/${id}`, { headers: admin(token),signal }).then(data)
export const confirmKnowledgeImport = (id, overwrite, token) =>
  client.post(`/knowledge/imports/${id}/confirm`, { overwrite }, { headers: admin(token) }).then(data)
export const searchKnowledge = (body, token) =>
  client.post('/knowledge/retrieve', body, { headers: admin(token), timeout: 90000 }).then(data)
export const getReportPdf = url => client.get(url, { baseURL: '', responseType: 'blob' }).then(response => response.data)
export const generateGrowthReport = fieldId => client.post(`/reports/growth/${fieldId}`).then(data)
export const getGrowthReports = fieldId => client.get(`/reports/growth/${fieldId}`).then(data)

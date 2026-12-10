import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import { streamQuestion } from '../api/knowledge'

const continuePrompt = '请接着上一条回答继续补充剩余要点，不要重复前面已说过的内容'
const historyAnswerLimit = 8000

const byStage = {
  苗期: ['苗期如何清棵蹲苗？','怎样识别苗期根腐病？','当前地块是否需要补水？','怎样检查缺苗和弱苗？'],
  花针期: ['花针期如何判断补钙时机？','如何识别旺长并安排化控？','如何巡查白绢病？','花针期如何根据墒情安排灌溉？'],
  结荚期: ['结荚期如何补钙？','如何判断结荚期墒情是否适宜？','如何巡查白绢病？','结荚初期怎样判断是否需要化控？'],
  饱果期: ['饱果期怎样识别叶斑病？','连续阴雨如何预防荚果霉变？','当前墒情适合继续灌溉吗？','如何判断荚果充实程度？'],
  收获期: ['如何判断最佳收获期？','采收后如何防范黄曲霉？','连阴雨如何安排收获与晾晒？','收获前如何检查叶斑病和落叶？'],
}
export const stageCards = {
  出苗期: { water:'出苗不齐时如何复核地温、墒情和补水时机？', pest:'出苗期如何识别低温烂种与苗期病害？', weather:'降温连雨时如何保护正在出苗的花生？' },
  苗期: { water:'苗期如何根据墒情安排补水？', pest:'怎样识别苗期根腐病？', weather:'苗期遇到低温连雨如何排涝护苗？' },
  花针期: { water:'花针期如何结合墒情安排灌溉和补钙？', pest:'花针期如何巡查白绢病？', weather:'花针期遇到持续高温怎么管理？' },
  结荚期: { water:'结荚期怎么判断墒情与补钙时机？', pest:'结荚期如何巡查白绢病？', weather:'结荚期暴雨积水后先做什么？' },
  饱果期: { water:'饱果期当前墒情适合继续灌溉吗？', pest:'饱果期怎样识别叶斑病？', weather:'连续阴雨如何预防荚果霉变？' },
  收获期: { variety:'如何结合品种熟期判断最佳收获期？', water:'收获前如何管理墒情？', pest:'采收后如何防范黄曲霉？', weather:'连阴雨如何安排收获与晾晒？' },
}
export const stageQuestions = stage => byStage[stage] ?? [
  '如何结合地温和墒情确定播期？','如何选择适宜的花生品种？',
  '播种前怎样准备土壤？','近期天气会怎样影响田间管理？',
]

export function useKnowledgeConversation(fieldId, timeline, completed) {
  const turns=ref([])
  const question=ref('')
  const sessionId=ref(null)
  const pending=computed(()=>turns.value.some(turn=>turn.pending))
  let request
  function nearBottom() {
    const area=timeline.value
    return !area||area.scrollHeight-area.clientHeight-area.scrollTop<60
  }
  async function scroll(follow=nearBottom()) {
    await nextTick()
    if(follow&&timeline.value) timeline.value.scrollTop=timeline.value.scrollHeight
  }
  function stop() {
    request?.abort()
  }
  function reset() {
    stop()
    request=undefined
    turns.value=[]
    question.value=''
    sessionId.value=null
  }
  onBeforeUnmount(reset)

  function continueAnswer(index) {
    return send(continuePrompt, turns.value.slice(0,index+1))
  }

  function openSession(entries) {
    reset()
    turns.value=entries
    sessionId.value=entries[0]?.sessionId
    scroll(true)
  }
  function retry(index) {
    const turn=turns.value[index]
    if(!turn||pending.value) return
    const previous=turns.value.slice(0,index)
    turns.value.splice(index,1)
    return send(turn.question,previous,false)
  }
  function keyboardSend(event) {
    if(!event.shiftKey&&!event.isComposing&&event.keyCode!==229) {
      event.preventDefault()
      send()
    }
  }

  async function send(text=question.value, previousTurns=turns.value, consumeDraft=text===question.value) {
    const prompt=text.trim()
    if(!prompt||pending.value) return
    const active=new AbortController()
    request=active
    const completedTurns=previousTurns.filter(turn=>turn.id&&turn.answer)
    const recent=completedTurns.slice(-3)
    if(prompt===continuePrompt && recent.every(turn=>turn.question===continuePrompt)) {
      const topic=completedTurns.findLast(turn=>turn.question!==continuePrompt)
      if(topic && recent.length===3) recent[0]=topic
    }
    const history=recent.map(({question,answer})=>{
      if(answer.length<=historyAnswerLimit) return {question,answer}
      const start=answer.slice(0,400)+'\n[…]\n'
      return {question,answer:start+answer.slice(-(historyAnswerLimit-start.length))}
    })
    const follow=nearBottom()
    turns.value.push({question:prompt,pending:true,answer:'',sources:[],stage:''})
    const turn=turns.value.at(-1)
    if(consumeDraft) question.value=''
    scroll(follow)
    try {
      const answer=await streamQuestion({question:prompt,fieldId:fieldId(),sessionId:sessionId.value,history},active.signal,(event,data)=>{
        if(request!==active) return
        const follow=nearBottom()
        if(event==='stage') {
          turn.stage=data.message
          if(data.hits!=null) turn.hits=data.hits
        }
        if(event==='delta') turn.answer+=data.text
        if(event==='sources') turn.sources=data
        scroll(follow)
      })
      if(request===active) {
        const follow=nearBottom()
        Object.assign(turn,answer)
        sessionId.value=answer.sessionId
        scroll(follow)
        completed?.()
      }
    } catch(error) {
      if(request===active) {
        if(active.signal.aborted) turn.stopped=true
        else turn.error=error.message
      }
    } finally {
      if(request===active) {
        const follow=nearBottom()
        turn.pending=false
        request=undefined
        scroll(follow)
      }
    }
  }
  return {turns,question,pending,sessionId,send,continueAnswer,stop,reset,scroll,openSession,retry,keyboardSend}
}

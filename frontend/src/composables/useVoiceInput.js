import { onBeforeUnmount, ref } from 'vue'

export function useVoiceInput() {
  const Recognition = window.SpeechRecognition || window.webkitSpeechRecognition
  const listening = ref(false), transcript = ref(''), error = ref('')
  let current
  function start() {
    if (!Recognition || current) return
    const recognition = new Recognition()
    current = recognition
    recognition.lang = 'zh-CN'
    recognition.interimResults = true
    error.value = transcript.value = ''
    recognition.onresult = event => {
      if (current === recognition) transcript.value = Array.from(event.results, r => r[0].transcript).join('')
    }
    recognition.onerror = event => {
      if (current === recognition && event.error !== 'aborted') error.value =
        event.error === 'not-allowed' ? '请允许使用麦克风' : '未能识别语音，请重试'
    }
    recognition.onend = () => { if (current === recognition) stop() }
    try {
      recognition.start()
      listening.value = true
    } catch (e) {
      current = null
      error.value = e.message
    }
  }
  function stop() {
    const recognition = current
    current = null
    listening.value = false
    recognition?.stop()
  }
  onBeforeUnmount(stop)
  return { supported: !!Recognition, listening, transcript, start, stop, toggle: () => listening.value ? stop() : start(), error }
}

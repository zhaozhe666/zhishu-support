import { shallowRef, watch } from 'vue'
import { session } from '../auth'

// 下一步建单时直接取所选轮次的 question，保留用户输入的换行和空格。
export const selectedTurn = shallowRef<{ number: number; question: string } | null>(null)
watch(session, () => { selectedTurn.value = null }, { flush: 'sync' })

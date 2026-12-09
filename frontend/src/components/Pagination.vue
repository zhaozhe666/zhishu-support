<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{ page: number; size: number; total: number; disabled?: boolean }>()
const emit = defineEmits<{ change: [page: number] }>()

const lastPage = computed(() => Math.max(1, Math.ceil(props.total / props.size)))
</script>

<template>
  <nav v-if="total > size" class="pagination" aria-label="分页">
    <button type="button" class="btn btn--secondary" :disabled="disabled || page <= 1" @click="emit('change', page - 1)">
      上一页
    </button>
    <span class="pagination__status" role="status">第 {{ page }} / {{ lastPage }} 页 · 共 {{ total }} 条</span>
    <button type="button" class="btn btn--secondary" :disabled="disabled || page >= lastPage" @click="emit('change', page + 1)">
      下一页
    </button>
  </nav>
</template>

import { reactive } from 'vue';
import axios from './axios';
import { $tc } from '../locales/setupI18n';

const displayNames = reactive(new Map());
const pending = new Set();
const queued = [];

async function loadDisplayNames() {
  const userNames = queued.splice(0);
  for (let offset = 0; offset < userNames.length; offset += 100) {
    const batch = userNames.slice(offset, offset + 100);
    try {
      const response = await axios.post('/controller/users/displayNames', batch);
      if (response.code === 2000) {
        for (const userName of batch) {
          displayNames.set(userName, response.data[userName] || null);
        }
      }
    } catch {
      // Keep the fallback if the lookup fails.
    } finally {
      for (const userName of batch) pending.delete(userName);
    }
  }
}

export function displayUserName(userName) {
  if (typeof userName !== 'string' || !/^feishu_[0-9a-f]{64}$/.test(userName)) {
    return userName || '';
  }
  if (!displayNames.has(userName) && !pending.has(userName)) {
    pending.add(userName);
    queued.push(userName);
    if (queued.length === 1) queueMicrotask(loadDisplayNames);
  }
  return displayNames.get(userName) || $tc('loginTS.user.feishuUser');
}

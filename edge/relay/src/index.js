// Cloudflare Worker 入口。逻辑在 relay.js，说明见那里的开头。
import { handle } from './relay.js';

export default {
  async fetch(request, env) {
    try {
      return await handle(request, env);
    } catch {
      // Worker 自己出了意外：把请求原样交回源站，查询照常进行。
      return fetch(request);
    }
  },
};

// HPP 离线金标插件：零网络，覆盖 home / catalog / search / media 五个动作
// 与 hg.storage / hg.settings / hg.codec / hg.crypto。

export const meta = {
  id: 'demo',
  name: '演示源',
  version: '1.0.0',
  protocol: 1,
  description: 'HPP 离线金标：零网络，覆盖 home/catalog/search/detail/play',
  author: 'meow-test',
  settings: [
    { key: 'greeting', type: 'text', label: '问候', default: 'hi' },
  ],
};

const ITEMS = [
  {
    id: '101',
    title: '替身新娘',
    cover: 'https://img.example/101.jpg',
    tags: ['短剧'],
    score: 8.5,
    episodeCount: 12,
    status: 'finished',
    description: '测试条目',
  },
  {
    id: '102',
    title: '总裁的契约',
    cover: { url: 'https://img.example/102.jpg' },
    tags: [],
    episodeCount: 3,
    status: 'ongoing',
  },
];

export default function (hg) {
  function pageOf(cursor) {
    const n = parseInt(cursor || '1', 10);
    return Number.isFinite(n) && n > 0 ? n : 1;
  }

  return {
    home: {
      async getSections(params, ctx) {
        return {
          items: [{ id: 'latest', title: '最新', layout: 'grid', items: ITEMS }],
          next: null,
        };
      },
    },

    catalog: {
      async getCategories() {
        return [
          { id: 'new', label: '最新' },
          { id: 'hot', label: '热门' },
        ];
      },
      async list(params, ctx) {
        const page = pageOf(params && params.cursor);
        // 三页：每页 2 条；next 用「页码」字符串，验证 cursor 映射
        const items = ITEMS.map((it) => Object.assign({}, it, {
          id: it.id + '-' + page,
          title: '分类:' + ((params && params.categoryId) || '') + ':' + page,
        }));
        return { items, next: page < 3 ? String(page + 1) : null, total: 6 };
      },
    },

    search: {
      async search(params, ctx) {
        const q = params && params.query ? String(params.query) : '';
        return {
          items: [{ id: 's1', title: '搜索:' + q, episodeCount: 1, status: 'finished' }],
          next: null,
        };
      },
    },

    media: {
      async getDetail(params, ctx) {
        const id = params && params.id;
        const saved = await hg.storage.get('visits');
        const n = (parseInt(saved || '0', 10) || 0) + 1;
        await hg.storage.set('visits', String(n));
        const digest = hg.codec.hexEncode(hg.crypto.digest('sha256', 'abc')).slice(0, 8);
        return {
          id: String(id),
          title: '详情:' + id + '#' + n,
          cover: 'https://img.example/' + id + '.jpg',
          tags: ['短剧'],
          description: 'sha=' + digest + ' greet=' + hg.settings.get('greeting'),
          playlists: [
            {
              id: 'main',
              label: '线路一',
              episodes: [
                { id: 'e1', index: 1, label: '第1集' },
                { id: 'e2', index: 2, label: '第2集' },
              ],
            },
            {
              id: 'line2',
              label: '线路二',
              episodes: [{ id: 'x1', index: 1, label: '正片' }],
            },
          ],
        };
      },

      async resolvePlayback(params, ctx) {
        const mediaId = params && params.mediaId;
        const ep = params && params.episodeId;
        const nonce = hg.codec.hexEncode(hg.crypto.randomBytes(4));
        return {
          streams: [
            {
              url: 'https://cdn.example/' + mediaId + '/' + ep + '.m3u8?k=' + nonce,
              kind: 'media',
              format: 'hls',
              headers: { Referer: 'https://demo.example/' },
            },
          ],
        };
      },
    },
  };
}

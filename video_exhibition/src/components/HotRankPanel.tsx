import { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { axios } from '../api/axios';
import styles from './HotRankPanel.module.css';

interface ContentItem {
  videoId: string;
  rank: number;
  imageUrl: string;
  title: string;
  category?: string;
  description?: string;
  viewCount: number;
}

interface RankResponse {
  success: boolean;
  type?: string;
  title?: string;
  data?: ContentItem[];
  total?: number;
  message?: string;
  pending?: boolean;
  asOf?: number;
  stale?: boolean;
  coverageStart?: number;
  partial?: boolean;
}

type TabKey = 'realtime' | 'daily' | 'weekly' | 'monthly';
type CategoryKey = 'all' | 'movie' | 'drama' | 'variety';

const TABS: Array<{ key: TabKey; label: string }> = [
  { key: 'realtime', label: '实时榜（近5分钟）' },
  { key: 'daily', label: '日榜' },
  { key: 'weekly', label: '周榜' },
  { key: 'monthly', label: '月榜' },
];

const RANK_API_BY_TAB: Record<TabKey, string> = {
  realtime: '/api/videos/rank/realtime',
  daily: '/api/videos/rank/daily',
  weekly: '/api/videos/rank/weekly',
  monthly: '/api/videos/rank/monthly',
};

interface HotRankPanelProps {
  category: CategoryKey;
}

function HotRankPanel({ category }: HotRankPanelProps) {
  const [rankItems, setRankItems] = useState<ContentItem[]>([]);
  const [status, setStatus] = useState<'loading' | 'ready' | 'pending' | 'error'>('loading');
  const [snapshot, setSnapshot] = useState<RankResponse>();
  const [activeTab, setActiveTab] = useState<TabKey>('realtime');
  const navigate = useNavigate();

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    let timer: number | undefined;
    let fetching = false;
    setStatus('loading');
    setRankItems([]);
    setSnapshot(undefined);

    const fetchRanks = async () => {
      if (signal.aborted || document.hidden || fetching) return;
      fetching = true;
      let refresh = activeTab === 'realtime';
      try {
        const endpoint = RANK_API_BY_TAB[activeTab];
        const { data } = await axios.get<RankResponse>(endpoint, {
          params: { top: 10, category },
          timeout: 6000,
          validateStatus: code => code === 200 || code === 503,
          signal,
        });
        if (signal.aborted) return;

        if (!data?.success || !Array.isArray(data.data)) {
          setRankItems([]);
          setSnapshot(undefined);
          setStatus(data?.pending ? 'pending' : 'error');
          refresh = true;
          return;
        }
        setRankItems(data.data);
        setSnapshot(data);
        setStatus('ready');
      } catch {
        if (signal.aborted) return;
        setRankItems([]);
        setSnapshot(undefined);
        setStatus('error');
        refresh = true;
      } finally {
        fetching = false;
        if (refresh && !document.hidden && !signal.aborted) timer = window.setTimeout(fetchRanks, 10000);
      }
    };

    const onVisibilityChange = () => {
      window.clearTimeout(timer);
      if (!document.hidden) fetchRanks();
    };
    document.addEventListener('visibilitychange', onVisibilityChange);
    fetchRanks();

    return () => {
      controller.abort();
      window.clearTimeout(timer);
      document.removeEventListener('visibilitychange', onVisibilityChange);
    };
  }, [activeTab, category]);

  return (
    <div className={styles.hotRankPanel}>
      <div className={styles.tabs}>
        {TABS.map((tab) => (
          <button
            key={tab.key}
            className={`${styles.tabButton} ${activeTab === tab.key ? styles.tabButtonActive : ''}`}
            onClick={() => setActiveTab(tab.key)}
          >
            {tab.label}
          </button>
        ))}
      </div>
      {snapshot?.asOf && (
        <p className={styles.realtimeHint}>
          {activeTab === 'realtime' && '最近 5 分钟 · '}
          统计至 {new Date(snapshot.asOf).toLocaleTimeString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })}
          {snapshot.stale && ' · 更新延迟'}
          {snapshot.partial && snapshot.coverageStart &&
            ` · 从 ${new Date(snapshot.coverageStart).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })} 起统计`}
        </p>
      )}

      <div className={styles.rankList}>
        {status === 'loading' && <div className={styles.realtimeHint}>加载中...</div>}
        {status === 'pending' && <div role="status" className={styles.realtimeHint}>榜单生成中，请稍候</div>}
        {status === 'error' && <div role="alert" className={styles.realtimeHint}>热榜暂不可用，稍后自动重试</div>}
        {status === 'ready' && rankItems.length === 0 && (
          <div className={styles.realtimeHint}>暂无上榜视频</div>
        )}
        {rankItems.map((item) => (
          <div
            key={item.videoId}
            className={styles.rankItem}
            onClick={() => navigate(`/video/${encodeURIComponent(item.videoId)}`)}
          >
            <span className={styles.rankNumber}>{item.rank}</span>
            <img src={item.imageUrl} alt={item.title} className={styles.rankImage} />
            <div className={styles.info}>
              <h4 className={styles.infoTitle}>{item.title}</h4>
              <p className={styles.infoView}>浏览 {item.viewCount} 次</p>
            </div>
          </div>
        ))}
      </div>
    </div>
  );
}

export default HotRankPanel;

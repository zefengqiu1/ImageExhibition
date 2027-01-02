import { v4 as uuidv4 } from 'uuid';
import { axios } from '../api/axios';

interface UserInfo {
  userId: string;
  sessionId: string;
  deviceType: 'mobile' | 'desktop' | 'tablet';
  browser: string;
  os: string;
  screenResolution: string;
}

interface PageViewEvent {
  eventType: 'page_view';
  pageType: 'home' | 'list' | 'detail' | 'search';
  pageUrl: string;
  referrer: string;
  timestamp: number;
}

interface VideoViewEvent {
  eventId: string;
  eventType: 'video_view';
  videoId: string;
  videoTitle: string;
  category: string;
  viewDuration?: number;
  scrollDepth?: number;
  timestamp: number;
}

interface SearchEvent {
  eventId: string;
  eventType: 'search';
  keyword: string;
  resultCount: number;
  clickedResults?: string[];
  clickPositions?: number[];
  sortType: string;
  filters: {
    category?: string;
  };
  timestamp: number;
}

type AnalyticsEvent = VideoViewEvent | SearchEvent;
type PageType = PageViewEvent['pageType'];

interface PendingEvent {
  event: AnalyticsEvent;
  attempts: number;
  readyAt: number;
}

interface Receipt {
  index: number;
  eventId: string;
  status: 'accepted' | 'rejected' | 'retryable';
}

class Analytics {
  private endpoint = '/api/analytics/track';
  private userInfo: UserInfo;
  private eventQueue: PendingEvent[] = [];
  private inFlight = false;
  private timer?: number;

  private toDurationSeconds(startTimestampMs: number) {
    const elapsedMs = Date.now() - startTimestampMs;
    return Math.max(0, Math.floor(elapsedMs / 1000));
  }

  constructor() {
    this.userInfo = this.initUserInfo();
    this.setupBeforeUnload();
  }

  private initUserInfo(): UserInfo {
    // 获取或创建 userId (使用 localStorage 持久化)
    let userId = localStorage.getItem('analytics_user_id');
    if (!userId) {
      userId = uuidv4();
      localStorage.setItem('analytics_user_id', userId);
    }

    // 获取或创建 sessionId (使用 sessionStorage)
    let sessionId = sessionStorage.getItem('analytics_session_id');
    if (!sessionId) {
      sessionId = uuidv4();
      sessionStorage.setItem('analytics_session_id', sessionId);
    }

    return {
      userId,
      sessionId,
      deviceType: this.getDeviceType(),
      browser: this.getBrowser(),
      os: this.getOS(),
      screenResolution: `${window.screen.width}x${window.screen.height}`
    };
  }

  private getDeviceType(): 'mobile' | 'desktop' | 'tablet' {
    const ua = navigator.userAgent;
    if (/(tablet|ipad|playbook|silk)|(android(?!.*mobi))/i.test(ua)) {
      return 'tablet';
    }
    if (/Mobile|Android|iP(hone|od)|IEMobile|BlackBerry|Kindle|Silk-Accelerated|(hpw|web)OS|Opera M(obi|ini)/.test(ua)) {
      return 'mobile';
    }
    return 'desktop';
  }

  private getBrowser(): string {
    const ua = navigator.userAgent;
    if (ua.indexOf('Chrome') > -1) return 'Chrome';
    if (ua.indexOf('Firefox') > -1) return 'Firefox';
    if (ua.indexOf('Safari') > -1) return 'Safari';
    if (ua.indexOf('Edge') > -1) return 'Edge';
    return 'Other';
  }

  private getOS(): string {
    const ua = navigator.userAgent;
    if (ua.indexOf('Win') > -1) return 'Windows';
    if (ua.indexOf('Mac') > -1) return 'MacOS';
    if (ua.indexOf('Linux') > -1) return 'Linux';
    if (ua.indexOf('Android') > -1) return 'Android';
    if (ua.indexOf('iOS') > -1) return 'iOS';
    return 'Other';
  }

  /**
   * 页面浏览埋点
   */
  trackPageView(_pageType: PageType, _additionalData?: Partial<PageViewEvent>) {
    // Page view reporting has been disabled.
  }

  /**
   * 视频浏览埋点
   */
  trackVideoView(videoData: {
    videoId: string;
    videoTitle: string;
    category: string;
  }) {
    // 一次新浏览只在这里生成一次 UUID 和发生时间。后续发送失败时复用整个事件，
    // 这样 Worker 收到重投消息后，ClickHouse 仍能在同一时间窗口内按 event_id 计一次。
    const event: VideoViewEvent = {
      eventType: 'video_view',
      ...videoData,
      eventId: uuidv4(),
      timestamp: Date.now()
    };
    this.addEvent(event);

    // 返回一个函数用于更新浏览时长和滚动深度
    const startTime = Date.now();
    return {
      updateDuration: () => {
        event.viewDuration = this.toDurationSeconds(startTime);
      },
      updateScrollDepth: (depth: number) => {
        event.scrollDepth = depth;
      }
    };
  }

  /**
   * 搜索埋点
   */
  trackSearch(searchData: {
    keyword: string;
    resultCount: number;
    sortType: string;
    filters?: SearchEvent['filters'];
  }) {
    const event: SearchEvent = {
      eventType: 'search',
      ...searchData,
      eventId: uuidv4(),
      filters: searchData.filters || {},
      timestamp: Date.now()
    };
    this.addEvent(event);

    // 返回方法用于记录点击
    return {
      recordClick: (videoId: string, position: number) => {
        if (!event.clickedResults) event.clickedResults = [];
        if (!event.clickPositions) event.clickPositions = [];
        event.clickedResults.push(videoId);
        event.clickPositions.push(position);
      }
    };
  }

  private addEvent(event: AnalyticsEvent) {
    this.eventQueue.push({ event, attempts: 0, readyAt: Date.now() });
    this.schedule();
  }

  private schedule() {
    if (this.inFlight || !this.eventQueue.length) return;
    this.eventQueue.sort((a, b) => a.readyAt - b.readyAt);
    this.eventQueue.length = Math.min(this.eventQueue.length, 200);
    window.clearTimeout(this.timer);
    this.timer = window.setTimeout(() => this.flush(), Math.max(0, this.eventQueue[0].readyAt - Date.now()));
  }

  private async flush() {
    if (this.inFlight) return;
    const now = Date.now();
    const batch = this.eventQueue.splice(0, Math.min(20, this.eventQueue.filter(p => p.readyAt <= now).length));
    if (!batch.length) return this.schedule();
    this.inFlight = true;
    const events = batch.map(p => p.event);
    let retry = batch;
    try {
      const { data } = await axios.post<{ results: Receipt[] }>(
        this.endpoint, { userInfo: this.userInfo, events }, { timeout: 6000 },
      );
      // 同一批可能部分成功。只有序号和事件 ID 都匹配的回执才可信，已接收或明确拒绝的事件结束重试。
      retry = batch.filter(({ event }, index) => {
        const receipt = data?.results?.[index];
        return !receipt || receipt.index !== index || receipt.eventId !== event.eventId ||
          (receipt.status !== 'accepted' && receipt.status !== 'rejected');
      });
    } catch {
      // 请求超时时 Kafka 可能已经收到了消息。保留初始的 retry = batch，按原 ID 和原时间重发。
    } finally {
      // 只更新重试次数和下次发送时间，最多重试 5 次，依次等待 1、2、4、8、16 秒。
      retry.forEach(p => {
        if (p.attempts < 5) {
          this.eventQueue.push({ ...p, attempts: p.attempts + 1, readyAt: Date.now() + 1000 * 2 ** p.attempts });
        }
      });
      this.inFlight = false;
      this.schedule();
    }
  }

  private setupBeforeUnload() {
    window.addEventListener('pagehide', () => {
      if (!this.eventQueue.length || !navigator.sendBeacon) return;
      const events = this.eventQueue.slice(0, 20).map(p => p.event);
      const body = new Blob([JSON.stringify({ userInfo: this.userInfo, events })], { type: 'application/json' });
      navigator.sendBeacon(axios.getUri({ url: this.endpoint }), body);
    });
  }
}

// 创建单例
export const analytics = new Analytics();

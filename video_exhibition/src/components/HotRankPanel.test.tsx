import { act, fireEvent, render, screen } from '@testing-library/react';
import { axios } from '../api/axios';
import HotRankPanel from './HotRankPanel';

jest.mock('../api/axios', () => ({ axios: { get: jest.fn() } }));
jest.mock('react-router-dom', () => ({ useNavigate: () => jest.fn() }), { virtual: true });

const get = axios.get as jest.Mock;

beforeEach(() => {
  jest.useFakeTimers();
  get.mockReset();
});

afterEach(() => {
  jest.restoreAllMocks();
  jest.useRealTimers();
});

test('refreshes the visible realtime tab only and distinguishes empty, pending and degraded states', async () => {
  const visibility = jest.spyOn(document, 'hidden', 'get').mockReturnValue(false);
  get.mockResolvedValueOnce({ data: { success: true, asOf: 1798732880000, stale: true, data: [] } })
    .mockResolvedValueOnce({ data: { success: false, pending: true } })
    .mockResolvedValueOnce({ data: { success: false, pending: false } })
    .mockResolvedValue({ data: { success: true, data: [] } });
  const panel = render(<HotRankPanel category="movie" />);
  await act(async () => { await Promise.resolve(); });
  expect(screen.getByText('暂无上榜视频')).toBeInTheDocument();
  expect(screen.getByText(/更新延迟/)).toHaveTextContent('最近 5 分钟');
  await act(async () => { jest.advanceTimersByTime(10000); });
  expect(screen.getByText(/榜单生成中/)).toBeInTheDocument();
  visibility.mockReturnValue(true);
  fireEvent(document, new Event('visibilitychange'));
  await act(async () => { jest.advanceTimersByTime(30000); });
  expect(get).toHaveBeenCalledTimes(2);
  visibility.mockReturnValue(false);
  await act(async () => { fireEvent(document, new Event('visibilitychange')); });
  expect(screen.getByRole('alert')).toHaveTextContent('暂不可用');
  await act(async () => { fireEvent.click(screen.getByText('周榜')); });
  await act(async () => { jest.advanceTimersByTime(30000); });
  expect(get).toHaveBeenCalledTimes(4);
  panel.unmount();
});

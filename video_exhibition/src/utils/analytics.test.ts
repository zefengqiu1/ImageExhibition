import { axios } from '../api/axios';

jest.mock('../api/axios', () => ({ axios: { post: jest.fn() } }));
jest.mock('uuid', () => {
  let next = 0;
  return { v4: () => `id-${++next}` };
});

test('retries only unconfirmed events and retains their original ID and timestamp', async () => {
  jest.useFakeTimers();
  const { analytics } = require('./analytics');
  const post = axios.post as jest.Mock;
  post.mockImplementationOnce((_url: string, payload: any) => Promise.resolve({
    data: { results: payload.events.map((event: any, index: number) => ({
      index, eventId: event.eventId, status: ['accepted', 'retryable', 'rejected'][index],
    })) },
  })).mockImplementationOnce(() => Promise.reject(new Error('timeout'))).mockImplementationOnce((_url: string, payload: any) =>
    Promise.resolve({ data: { results: [{ index: 0, eventId: payload.events[0].eventId, status: 'accepted' }] } }),
  );
  for (let i = 0; i < 3; i++) {
    analytics.trackVideoView({ videoId: 'v1', category: 'movie', videoTitle: 'V1' });
  }
  jest.advanceTimersByTime(0);
  await Promise.resolve();
  const original = post.mock.calls[0][1].events;
  expect(new Set(original.map((e: any) => e.eventId)).size).toBe(3);
  jest.advanceTimersByTime(1000);
  await Promise.resolve();
  expect(post.mock.calls[1][1].events).toEqual([original[1]]);
  jest.advanceTimersByTime(2000);
  await Promise.resolve();
  expect(post.mock.calls[2][1].events).toEqual([original[1]]);
  jest.advanceTimersByTime(60000);
  expect(post).toHaveBeenCalledTimes(3);
  jest.useRealTimers();
});

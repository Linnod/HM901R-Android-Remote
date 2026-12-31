// A posted task allows input and painting without a chain of clamped timers.
const nextTask = () => scheduler.postTask(() => {});

// Native sort is fast on small runs, but a full-library collation can block
// touch events for many frames. Merge sorted runs in short, cancellable steps.
export async function orderTracks(tracks, compare, active, pause = nextTask) {
  const run = 256, count = tracks.length;
  let from = new Array(count), to = new Array(count);
  let deadline = performance.now() + 5;
  for (let start = 0; start < count; start += run) {
    const part = tracks.slice(start, start + run).sort(compare);
    for (let i = 0; i < part.length; i++) from[start + i] = part[i];
    if (performance.now() >= deadline) {
      await pause();
      if (!active()) return null;
      deadline = performance.now() + 5;
    }
  }
  for (let width = run; width < count; width *= 2) {
    for (let start = 0; start < count; start += 2 * width) {
      const mid = Math.min(start + width, count), end = Math.min(mid + width, count);
      let a = start, b = mid;
      for (let i = start; i < end; i++) {
        to[i] = b === end || (a < mid && compare(from[a], from[b]) <= 0) ? from[a++] : from[b++];
        if ((i + 1) % run === 0 && performance.now() >= deadline) {
          await pause();
          if (!active()) return null;
          deadline = performance.now() + 5;
        }
      }
    }
    [from, to] = [to, from];
  }
  return from;
}

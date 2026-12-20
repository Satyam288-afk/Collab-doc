/**
 * Counts values in buckets that grow by 1%, so a percentile is off by at most 1%. Histograms from
 * different threads can be added together; percentiles cannot.
 */
export class Histogram {
  /** Values up to 10 minutes in milliseconds, from 0.01 ms. */
  private static readonly SMALLEST = 0.01;
  private static readonly GROWTH = Math.log(1.01);
  readonly counts: number[];
  max = 0;
  total = 0;

  /** Pass `counts` and `max` of another histogram to rebuild it, for example in another thread. */
  constructor(counts?: number[], max = 0) {
    this.counts = counts ?? new Array(Histogram.bucketOf(600_000) + 1).fill(0);
    this.total = this.counts.reduce((sum, count) => sum + count, 0);
    this.max = max;
  }

  private static bucketOf(value: number): number {
    return value <= Histogram.SMALLEST
      ? 0
      : Math.ceil(Math.log(value / Histogram.SMALLEST) / Histogram.GROWTH);
  }

  /** The largest value that falls into the bucket. */
  private static upperBound(bucket: number): number {
    return Histogram.SMALLEST * Math.exp(bucket * Histogram.GROWTH);
  }

  record(value: number): void {
    const bucket = Math.min(Histogram.bucketOf(value), this.counts.length - 1);
    this.counts[bucket]!++;
    this.total++;
    this.max = Math.max(this.max, value);
  }

  add(other: Histogram): void {
    other.counts.forEach((count, bucket) => (this.counts[bucket]! += count));
    this.total += other.total;
    this.max = Math.max(this.max, other.max);
  }

  /** The smallest bucket bound below which at least `fraction` of the values lie. */
  percentile(fraction: number): number {
    const wanted = Math.ceil(fraction * this.total);
    let seen = 0;
    for (let bucket = 0; bucket < this.counts.length; bucket++) {
      seen += this.counts[bucket]!;
      if (seen >= wanted && seen > 0) {
        return Math.min(Histogram.upperBound(bucket), this.max);
      }
    }
    return Number.NaN;
  }
}

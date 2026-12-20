import { expect, it } from 'vitest';
import { Histogram } from '../load/histogram.ts';
import { Random, randomSeed } from './random.ts';

it('gives percentiles within 1% of the exact ones, also after merging', () => {
  const random = new Random(randomSeed());
  const values = Array.from({ length: 20_000 }, () => Math.exp(random.next() * 10) / 10);
  const [first, second] = [new Histogram(), new Histogram()];
  values.forEach((value, i) => (i % 2 === 0 ? first : second).record(value));
  first.add(second);
  const sorted = values.toSorted((a, b) => a - b);
  for (const fraction of [0.5, 0.95, 0.99, 1]) {
    const exact = sorted[Math.ceil(fraction * sorted.length) - 1]!;
    const estimate = first.percentile(fraction);
    expect(estimate).toBeGreaterThanOrEqual(exact);
    expect(estimate).toBeLessThanOrEqual(exact * 1.01);
  }
  expect(first.total).toBe(values.length);
  expect(first.max).toBe(sorted.at(-1));
  expect(new Histogram(first.counts, first.max).percentile(0.5)).toBeCloseTo(first.percentile(0.5), 0);
  expect(new Histogram().percentile(0.5)).toBeNaN();
});

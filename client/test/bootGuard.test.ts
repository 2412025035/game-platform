import { beforeEach, describe, expect, it } from 'vitest';

import {
  BOOT_KEY,
  MAX_ATTEMPTS,
  beginBoot,
  markBootHealthy,
  readBootRecord,
  recoverIfCrashed,
  shouldRollback,
} from '../src/hotupdate/bootGuard';
import { memoryPointer } from '../src/hotupdate/loader';
import { METRIC_NAMES, inc, reset, snapshot } from '../src/hotupdate/metrics';

describe('bootGuard：启动崩溃回退', () => {
  let pointer: ReturnType<typeof memoryPointer>;

  beforeEach(() => {
    pointer = memoryPointer();
    pointer.set('h5.shell.buildId', 'b-2');
    pointer.set('h5.shell.previous', 'b-1');
  });

  it('同一个 build 反复启动时次数累加，换 build 重新计数', () => {
    expect(beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1').attempts).toBe(1);
    expect(beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1').attempts).toBe(2);
    expect(beginBoot(pointer, 'h5.shell.buildId', 'b-3', 'b-2').attempts).toBe(1);
  });

  it(`连续失败 ${MAX_ATTEMPTS} 次才回退，回退后指针指回上一个版本`, () => {
    for (let i = 0; i < MAX_ATTEMPTS - 1; i++) {
      beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1');
    }
    expect(recoverIfCrashed(pointer)).toBeNull();

    beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1');
    const recovered = recoverIfCrashed(pointer);
    expect(recovered).toEqual({ key: 'h5.shell.buildId', rolledBackTo: 'b-1' });
    expect(pointer.get('h5.shell.buildId')).toBe('b-1');
    expect(pointer.get(BOOT_KEY)).toBeNull();
  });

  it('没有上一个版本时移除指针，退回内置版本', () => {
    for (let i = 0; i < MAX_ATTEMPTS; i++) {
      beginBoot(pointer, 'h5.shell.buildId', 'b-2', null);
    }
    expect(recoverIfCrashed(pointer)).toEqual({ key: 'h5.shell.buildId', rolledBackTo: null });
    expect(pointer.get('h5.shell.buildId')).toBeNull();
  });

  it('健康启动清除记录', () => {
    beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1');
    markBootHealthy(pointer);
    expect(readBootRecord(pointer)).toBeNull();
    expect(recoverIfCrashed(pointer)).toBeNull();
  });

  it('坏数据当成没有记录（宁可不回退，也不写乱指针）', () => {
    pointer.set(BOOT_KEY, '{not json');
    expect(readBootRecord(pointer)).toBeNull();
    pointer.set(BOOT_KEY, JSON.stringify({ key: '', buildId: 'x', attempts: 9 }));
    expect(readBootRecord(pointer)).toBeNull();
    expect(shouldRollback(readBootRecord(pointer))).toBe(false);
  });
});

describe('metrics：进程内计数', () => {
  beforeEach(() => reset());

  it('计数并可取快照；快照是拷贝', () => {
    inc(METRIC_NAMES.failures);
    inc(METRIC_NAMES.failures);
    inc(METRIC_NAMES.deferred, 3);
    const snap = snapshot();
    expect(snap[METRIC_NAMES.failures]).toBe(2);
    expect(snap[METRIC_NAMES.deferred]).toBe(3);
    snap[METRIC_NAMES.failures] = 99;
    expect(snapshot()[METRIC_NAMES.failures]).toBe(2);
  });
});

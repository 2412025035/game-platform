import { beforeEach, describe, expect, it } from 'vitest';

import {
  BOOT_KEY_PREFIX,
  MAX_ATTEMPTS,
  beginBoot,
  bootKeyOf,
  markBootHealthy,
  readBootRecord,
  recoverIfCrashed,
  shouldRollback,
} from '../src/hotupdate/bootGuard';
import { memoryPointer } from '../src/hotupdate/loader';
import { METRIC_NAMES, inc, reset, snapshot } from '../src/hotupdate/metrics';

describe('bootGuard：按指针键分桶的启动崩溃回退', () => {
  let pointer: ReturnType<typeof memoryPointer>;

  beforeEach(() => {
    pointer = memoryPointer();
    pointer.set('h5.shell.buildId', 'b-2');
    pointer.set('h5.shell.previous', 'b-1');
  });

  it('启动记录按指针键分桶：shell 与 app 互不覆盖', () => {
    expect(bootKeyOf('h5.shell.buildId')).toBe('h5.boot.shell');
    expect(bootKeyOf('h5.app.buildId.doudizhu')).toBe('h5.boot.doudizhu');
    beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1');
    beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1');
    beginBoot(pointer, 'h5.app.buildId.doudizhu', 'b-ddz-1', 'b-ddz-0');
    expect(readBootRecord(pointer, 'h5.shell.buildId')?.attempts).toBe(2);
    expect(readBootRecord(pointer, 'h5.app.buildId.doudizhu')?.attempts).toBe(1);
    expect(pointer.get('h5.boot.shell')).not.toBeNull();
    expect(pointer.get('h5.boot.doudizhu')).not.toBeNull();
  });

  it('同一个指针键反复启动时次数累加，换 build 重新计数', () => {
    expect(beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1').attempts).toBe(1);
    expect(beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1').attempts).toBe(2);
    expect(beginBoot(pointer, 'h5.shell.buildId', 'b-3', 'b-2').attempts).toBe(1);
  });

  it(`连续失败 ${MAX_ATTEMPTS} 次才回退，回退后指针指回上一个版本`, () => {
    for (let i = 0; i < MAX_ATTEMPTS - 1; i++) {
      beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1');
    }
    expect(recoverIfCrashed(pointer)).toEqual([]);

    beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1');
    const recovered = recoverIfCrashed(pointer);
    expect(recovered).toEqual([{ key: 'h5.shell.buildId', rolledBackTo: 'b-1' }]);
    expect(pointer.get('h5.shell.buildId')).toBe('b-1');
    expect(pointer.get('h5.boot.shell')).toBeNull();
  });

  it('某个 app 的回退不影响外壳与其他 app 的启动记录', () => {
    pointer.set('h5.app.buildId.doudizhu', 'b-ddz-2');
    pointer.set('h5.app.buildId.mahjong', 'b-mj-2');
    for (let i = 0; i < MAX_ATTEMPTS; i++) {
      beginBoot(pointer, 'h5.app.buildId.doudizhu', 'b-ddz-2', 'b-ddz-1');
    }
    beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1');
    beginBoot(pointer, 'h5.app.buildId.mahjong', 'b-mj-2', 'b-mj-1');

    const recovered = recoverIfCrashed(pointer);
    expect(recovered).toEqual([{ key: 'h5.app.buildId.doudizhu', rolledBackTo: 'b-ddz-1' }]);
    expect(pointer.get('h5.app.buildId.doudizhu')).toBe('b-ddz-1');
    expect(pointer.get('h5.shell.buildId')).toBe('b-2');
    expect(readBootRecord(pointer, 'h5.shell.buildId')?.attempts).toBe(1);
    expect(readBootRecord(pointer, 'h5.app.buildId.mahjong')?.attempts).toBe(1);
  });

  it('没有上一个版本时移除指针，退回内置版本', () => {
    for (let i = 0; i < MAX_ATTEMPTS; i++) {
      beginBoot(pointer, 'h5.shell.buildId', 'b-2', null);
    }
    expect(recoverIfCrashed(pointer)).toEqual([{ key: 'h5.shell.buildId', rolledBackTo: null }]);
    expect(pointer.get('h5.shell.buildId')).toBeNull();
  });

  it('健康启动清除全部已登记的启动键（含按前缀兜底清理）', () => {
    beginBoot(pointer, 'h5.shell.buildId', 'b-2', 'b-1');
    beginBoot(pointer, 'h5.app.buildId.doudizhu', 'b-ddz-2', 'b-ddz-1');
    markBootHealthy(pointer);
    expect(readBootRecord(pointer, 'h5.shell.buildId')).toBeNull();
    expect(readBootRecord(pointer, 'h5.app.buildId.doudizhu')).toBeNull();
    expect(pointer.keys?.().filter((key) => key.startsWith(BOOT_KEY_PREFIX))).toEqual([]);
    expect(recoverIfCrashed(pointer)).toEqual([]);
  });

  it('坏数据 / 旧版单键记录当成没有记录（宁可不回退，也不写乱指针）', () => {
    pointer.set('h5.boot.shell', '{not json');
    expect(readBootRecord(pointer, 'h5.shell.buildId')).toBeNull();
    pointer.set('h5.boot.shell', JSON.stringify({ key: '', buildId: 'x', attempts: 9 }));
    expect(readBootRecord(pointer, 'h5.shell.buildId')).toBeNull();
    expect(shouldRollback(readBootRecord(pointer, 'h5.shell.buildId'))).toBe(false);
    // 旧版单一键 h5.boot 不再被消费
    pointer.set('h5.boot', JSON.stringify({ key: 'h5.shell.buildId', buildId: 'b-2', previous: 'b-1', attempts: 9 }));
    expect(recoverIfCrashed(pointer)).toEqual([]);
    expect(pointer.get('h5.shell.buildId')).toBe('b-2');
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

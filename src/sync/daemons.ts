import { execFileSync } from 'node:child_process';

const DAEMON = /GradleDaemon|gradle-daemon-main|KotlinCompileDaemon|kotlin-daemon/;

export function runningDaemons(): Set<number> {
  if (process.platform === 'win32') return new Set();
  try {
    const out = execFileSync('ps', ['-axo', 'pid=,command='], { encoding: 'utf8', maxBuffer: 32 * 1024 * 1024 });
    return new Set(daemonPids(out));
  } catch {
    return new Set();
  }
}

export function daemonPids(psOutput: string): number[] {
  const pids: number[] = [];
  for (const line of psOutput.split('\n')) {
    const match = /^\s*(\d+)\s+(.*)$/.exec(line);
    if (match && DAEMON.test(match[2]!) && /\bjava\b/.test(match[2]!)) pids.push(Number(match[1]));
  }
  return pids;
}

export function stopDaemons(pids: Iterable<number>): number[] {
  const running = runningDaemons();
  const stopped: number[] = [];
  for (const pid of pids) {
    if (!running.has(pid)) continue;
    try {
      process.kill(pid, 'SIGTERM');
      stopped.push(pid);
    } catch {

    }
  }
  return stopped;
}

export const REMOTE_ROW_HEIGHT_PX = 38;
export const REMOTE_LIST_OVERSCAN_ROWS = 12;

export type VirtualWindow = {
  startIndex: number;
  endIndex: number;
  topSpacerHeight: number;
  bottomSpacerHeight: number;
};

export function normalizeRemotePath(value: string): string {
  const normalized = `/${value || '/'}`.replace(/\\/g, '/').replace(/\/+/g, '/');
  if (normalized.length > 1) {
    return normalized.replace(/\/$/, '');
  }
  return '/';
}

export function parentRemotePath(value: string): string {
  const normalized = normalizeRemotePath(value);
  if (normalized === '/') {
    return '/';
  }
  const index = normalized.lastIndexOf('/');
  return index <= 0 ? '/' : normalized.slice(0, index);
}

function normalizedPathRank(normalizedPath: string): number {
  if (normalizedPath === '/') {
    return 0;
  }
  let slashes = 0;
  for (let i = 0; i < normalizedPath.length; i += 1) {
    if (normalizedPath.charCodeAt(i) === 47) {
      slashes += 1;
    }
  }
  return slashes + 1;
}

/**
 * O(depth) longest-prefix match against a set of normalized remote paths.
 * Walks ancestors from the path up to `/` using O(1) Set.has lookups.
 */
export function longestRemoteRuleMatch(path: string, rules: Set<string>): number {
  if (!rules || rules.size === 0) {
    return -1;
  }
  const normalized = normalizeRemotePath(path);
  if (normalized !== '/') {
    let candidate = normalized;
    while (true) {
      if (rules.has(candidate)) {
        return normalizedPathRank(candidate);
      }
      const slash = candidate.lastIndexOf('/');
      if (slash <= 0) {
        break;
      }
      candidate = candidate.slice(0, slash);
    }
  }
  return rules.has('/') ? 0 : -1;
}

export function isEffectivelySelected(
  path: string,
  selectedPaths: Set<string>,
  excludedPaths: Set<string>,
): boolean {
  const normalized = normalizeRemotePath(path);
  const selectedRank = longestRemoteRuleMatch(normalized, selectedPaths);
  if (selectedRank < 0) {
    return false;
  }
  const excludedRank = longestRemoteRuleMatch(normalized, excludedPaths);
  return excludedRank < 0 || selectedRank > excludedRank;
}

export function hasSelectedParent(path: string, selectedPaths: Set<string>): boolean {
  const normalized = normalizeRemotePath(path);
  const parent = parentRemotePath(normalized);
  return parent !== normalized && longestRemoteRuleMatch(parent, selectedPaths) >= 0;
}

export function computeVirtualWindow(
  totalCount: number,
  scrollTop: number,
  viewportHeight: number,
  rowHeight = REMOTE_ROW_HEIGHT_PX,
  overscan = REMOTE_LIST_OVERSCAN_ROWS,
): VirtualWindow {
  if (totalCount <= 0 || rowHeight <= 0) {
    return {startIndex: 0, endIndex: 0, topSpacerHeight: 0, bottomSpacerHeight: 0};
  }
  const safeScrollTop = Math.max(0, scrollTop);
  const safeViewport = Math.max(viewportHeight, rowHeight);
  const visibleCount = Math.ceil(safeViewport / rowHeight);
  // The offset can be past the end when the list has just become shorter.
  const lastFirstVisible = Math.max(0, totalCount - visibleCount);
  const firstVisible = Math.min(Math.floor(safeScrollTop / rowHeight), lastFirstVisible);
  const startIndex = Math.max(0, firstVisible - overscan);
  const endIndex = Math.min(totalCount, firstVisible + visibleCount + overscan);
  return {
    startIndex,
    endIndex,
    topSpacerHeight: startIndex * rowHeight,
    bottomSpacerHeight: Math.max(0, totalCount - endIndex) * rowHeight,
  };
}

let cachedModTimeFormatter: Intl.DateTimeFormat | null = null;

export function formatModTimeFast(value: string): string {
  if (!value) {
    return '-';
  }
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) {
    return '-';
  }
  if (!cachedModTimeFormatter) {
    cachedModTimeFormatter = new Intl.DateTimeFormat(undefined, {
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
    });
  }
  return cachedModTimeFormatter.format(date);
}

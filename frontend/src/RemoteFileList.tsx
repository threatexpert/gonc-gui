import {memo, useEffect, useLayoutEffect, useRef, useState} from 'react';
import {Icon} from './Icon';
import {
  REMOTE_LIST_OVERSCAN_ROWS,
  REMOTE_ROW_HEIGHT_PX,
  computeVirtualWindow,
  formatModTimeFast,
  isEffectivelySelected,
  normalizeRemotePath,
} from './remoteFileListState';

export type RemoteListEntry = {
  name: string;
  is_dir: boolean;
  link_target?: string;
  mod_time: string;
  size: number;
  path: string;
};

export type ReceivedLocalEntry = {
  saveDir: string;
  size: number;
};

type RemoteFileListLabels = {
  refreshing: string;
  notConnectedTitle: string;
  listHint: string;
  emptyFolder: string;
  name: string;
  modifiedTime: string;
  size: string;
  dir: string;
  file: string;
  localAvailable: string;
  revealFileLabel: string;
};

type Props = {
  hasRemoteList: boolean;
  remoteListLoading: boolean;
  receiveRunning: boolean;
  receiveStatusLabel: string;
  currentRemotePath: string;
  visibleEntries: RemoteListEntry[];
  selectedPaths: Set<string>;
  excludedPaths: Set<string>;
  receivedLocalFiles: Map<string, ReceivedLocalEntry>;
  receivedActionsUnavailable: boolean;
  lang: 'zh' | 'en';
  labels: RemoteFileListLabels;
  formatBytes: (value: number) => string;
  onToggleSelected: (path: string) => void;
  onBrowseRemotePath: (path: string) => void;
  onRevealReceivedFile: (file: RemoteListEntry) => void;
};

const DEFAULT_VIEWPORT_HEIGHT = 340;
const VIRTUALIZATION_THRESHOLD = 120;

export const RemoteFileList = memo(function RemoteFileList({
  hasRemoteList,
  remoteListLoading,
  receiveRunning,
  receiveStatusLabel,
  currentRemotePath,
  visibleEntries,
  selectedPaths,
  excludedPaths,
  receivedLocalFiles,
  receivedActionsUnavailable,
  lang,
  labels,
  formatBytes,
  onToggleSelected,
  onBrowseRemotePath,
  onRevealReceivedFile,
}: Props) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const [viewportHeight, setViewportHeight] = useState(DEFAULT_VIEWPORT_HEIGHT);
  const [scrollTop, setScrollTop] = useState(0);
  const scrollRafRef = useRef<number | null>(null);

  const shouldVirtualize = visibleEntries.length > VIRTUALIZATION_THRESHOLD;

  useLayoutEffect(() => {
    const el = containerRef.current;
    if (el) {
      el.scrollTop = 0;
    }
    setScrollTop(0);
  }, [currentRemotePath]);

  // Scroll events are ignored while the list is short, and the browser moves the
  // element itself when the content shrinks. Re-read the real offset before paint.
  useLayoutEffect(() => {
    const el = containerRef.current;
    if (el && shouldVirtualize) {
      setScrollTop(el.scrollTop);
    }
  }, [visibleEntries, shouldVirtualize]);

  useEffect(() => {
    const el = containerRef.current;
    if (!el || !shouldVirtualize) {
      return;
    }
    const updateHeight = () => {
      const next = el.clientHeight;
      if (next > 0) {
        setViewportHeight((prev) => (prev === next ? prev : next));
      }
    };
    updateHeight();
    if (typeof ResizeObserver !== 'undefined') {
      const observer = new ResizeObserver(updateHeight);
      observer.observe(el);
      return () => observer.disconnect();
    }
    window.addEventListener('resize', updateHeight);
    return () => window.removeEventListener('resize', updateHeight);
  }, [shouldVirtualize]);

  useEffect(() => {
    return () => {
      if (scrollRafRef.current !== null) {
        window.cancelAnimationFrame(scrollRafRef.current);
      }
    };
  }, []);

  const virtualWindow = shouldVirtualize
    ? computeVirtualWindow(
        visibleEntries.length,
        scrollTop,
        viewportHeight,
        REMOTE_ROW_HEIGHT_PX,
        REMOTE_LIST_OVERSCAN_ROWS,
      )
    : {
        startIndex: 0,
        endIndex: visibleEntries.length,
        topSpacerHeight: 0,
        bottomSpacerHeight: 0,
      };

  const renderedEntries = shouldVirtualize
    ? visibleEntries.slice(virtualWindow.startIndex, virtualWindow.endIndex)
    : visibleEntries;

  function handleScroll() {
    if (!shouldVirtualize) {
      return;
    }
    if (scrollRafRef.current !== null) {
      return;
    }
    scrollRafRef.current = window.requestAnimationFrame(() => {
      scrollRafRef.current = null;
      const el = containerRef.current;
      if (!el) {
        return;
      }
      const nextTop = el.scrollTop;
      setScrollTop((prev) => {
        const prevWin = computeVirtualWindow(
          visibleEntries.length,
          prev,
          viewportHeight,
          REMOTE_ROW_HEIGHT_PX,
          REMOTE_LIST_OVERSCAN_ROWS,
        );
        const nextWin = computeVirtualWindow(
          visibleEntries.length,
          nextTop,
          viewportHeight,
          REMOTE_ROW_HEIGHT_PX,
          REMOTE_LIST_OVERSCAN_ROWS,
        );
        if (prevWin.startIndex === nextWin.startIndex && prevWin.endIndex === nextWin.endIndex) {
          return prev;
        }
        return nextTop;
      });
    });
  }

  return (
    <div className="remote-list" ref={containerRef} onScroll={handleScroll}>
      {remoteListLoading && (
        <div className="remote-loading">
          <span className="spinner-dot" aria-hidden="true" />
          <span>{labels.refreshing}</span>
        </div>
      )}
      {!hasRemoteList ? (
        <div className="empty-state">
          <span className="empty-icon"><Icon name="folder" /></span>
          <strong>{receiveRunning ? receiveStatusLabel : labels.notConnectedTitle}</strong>
          <p>{labels.listHint}</p>
        </div>
      ) : visibleEntries.length === 0 ? (
        <div className="empty-state compact"><p>{labels.emptyFolder}</p></div>
      ) : (
        <>
          <div className="remote-row remote-head" aria-hidden="true">
            <span />
            <span>{labels.name}</span>
            <span>{labels.modifiedTime}</span>
            <span>{labels.size}</span>
            <span />
          </div>
          {virtualWindow.topSpacerHeight > 0 && (
            <div
              className="remote-virtual-spacer"
              style={{height: `${virtualWindow.topSpacerHeight}px`}}
              aria-hidden="true"
            />
          )}
          {renderedEntries.map((file) => {
            const received = file.is_dir ? undefined : receivedLocalFiles.get(normalizeRemotePath(file.path));
            const local = received?.size === file.size ? received : undefined;
            const selected = isEffectivelySelected(file.path, selectedPaths, excludedPaths);
            return (
              <div className={`remote-row${selected ? ' selected' : ''}`} key={file.path}>
                <input
                  type="checkbox"
                  checked={selected}
                  onChange={() => onToggleSelected(file.path)}
                  aria-label={file.name}
                />
                <span className="remote-name">
                  <span
                    className={`type-icon ${file.is_dir ? 'folder' : 'file'}`}
                    aria-label={file.is_dir ? labels.dir : labels.file}
                    title={file.is_dir ? labels.dir : labels.file}
                  >
                    <Icon name={file.is_dir ? 'folder' : 'file'} />
                  </span>
                  {file.is_dir ? (
                    <button
                      type="button"
                      className="folder-link"
                      onClick={() => onBrowseRemotePath(file.path)}
                      title={file.name}
                    >
                      {file.name}
                    </button>
                  ) : (
                    <strong className={local ? 'local-filename' : ''} title={file.name}>{file.name}</strong>
                  )}
                  {file.link_target && (
                    <small title={file.link_target}>
                      {file.size < 0
                        ? (lang === 'zh' ? '链接目标不可用' : 'Link target unavailable')
                        : (lang === 'zh' ? '链接' : 'Link')}
                    </small>
                  )}
                  {local && <span className="local-tag"><Icon name="check" />{labels.localAvailable}</span>}
                </span>
                <em>{file.link_target && file.size < 0 ? '—' : formatModTimeFast(file.mod_time)}</em>
                <em>{file.is_dir || file.size < 0 ? '' : formatBytes(file.size)}</em>
                <span className="remote-row-action">
                  {local && (
                    <button
                      className="reveal-received-file"
                      aria-label={labels.revealFileLabel}
                      title={labels.revealFileLabel}
                      disabled={receivedActionsUnavailable}
                      onClick={() => onRevealReceivedFile(file)}
                    >
                      <span className="reveal-folder-icon" aria-hidden="true"><Icon name="folderOpen" /></span>
                    </button>
                  )}
                </span>
              </div>
            );
          })}
          {virtualWindow.bottomSpacerHeight > 0 && (
            <div
              className="remote-virtual-spacer"
              style={{height: `${virtualWindow.bottomSpacerHeight}px`}}
              aria-hidden="true"
            />
          )}
        </>
      )}
    </div>
  );
});

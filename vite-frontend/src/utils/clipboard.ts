let activeManual: (() => void) | undefined;

export async function writeClipboard(text: string): Promise<void> {
  try { await navigator.clipboard.writeText(text); return; } catch {}
  const focused = document.activeElement;
  const input = focused instanceof HTMLTextAreaElement || focused instanceof HTMLInputElement ? focused : null;
  const start = input?.selectionStart;
  const end = input?.selectionEnd;
  const direction = input?.selectionDirection ?? undefined;
  const restoreFocus = () => {
    if (!(focused instanceof HTMLElement) || !focused.isConnected) return;
    focused.focus({preventScroll:true});
    if (input && start != null && end != null) input.setSelectionRange(start,end,direction);
  };
  const selection = window.getSelection();
  const ranges = selection ? Array.from({length: selection.rangeCount}, (_,i) => selection.getRangeAt(i).cloneRange()) : [];
  const field = document.createElement('textarea');
  const dialog = focused?.closest('[role="dialog"],dialog[open]') ?? Array.from(document.querySelectorAll('[aria-modal="true"]')).pop();
  field.readOnly = true;
  field.value = text;
  field.style.cssText = 'position:fixed;inset:0 auto auto 0;opacity:0';
  (dialog ?? document.body).appendChild(field);
  let copied = false;
  try {
    field.focus({preventScroll:true});
    field.select();
    field.setSelectionRange(0, field.value.length);
    copied = document.activeElement === field && field.selectionStart === 0 &&
      field.selectionEnd === field.value.length && document.execCommand('copy');
  } catch {
    copied = false;
  } finally {
    field.remove();
    restoreFocus();
    if (selection) {selection.removeAllRanges(); ranges.forEach(range => selection.addRange(range));}
  }
  if (!copied) {
    activeManual?.();
    const manual = document.createElement('dialog');
    manual.setAttribute('aria-label','手动复制');
    manual.style.cssText = 'position:fixed;inset:0;margin:auto;width:min(32rem,calc(100vw - 2rem));height:fit-content;max-height:85vh;overflow:auto;padding:1rem;border:1px solid GrayText;border-radius:0.75rem;background:Canvas;color:CanvasText';
    const label = document.createElement('label');
    label.textContent = '请手动复制以下内容';
    const value = document.createElement('textarea');
    value.readOnly = true;
    value.value = text;
    value.rows = Math.min(12, Math.max(3, value.value.split('\n').length));
    value.style.cssText = 'display:block;box-sizing:border-box;width:100%;margin:.5rem 0;padding:.5rem;border:1px solid GrayText';
    const close = document.createElement('button');
    close.textContent = '完成';
    close.type = 'button';
    close.style.cssText = 'padding:.4rem 1rem;border:1px solid GrayText;border-radius:.4rem';
    const dispose = () => {
      observer.disconnect();
      window.removeEventListener('keydown', onEscape, true);
      manual.onclose = null;
      manual.remove();
      if (activeManual === dispose) activeManual = undefined;
    };
    const dismiss = () => {
      const shouldRestore = manual.isConnected && activeManual === dispose;
      dispose();
      if (shouldRestore) restoreFocus();
    };
    const onEscape = (event: KeyboardEvent) => {
      if (!manual.isConnected || !manual.open || activeManual !== dispose) {
        dispose();
        return;
      }
      if (event.key !== 'Escape') return;
      event.preventDefault();
      event.stopImmediatePropagation();
      dismiss();
    };
    const observer = new MutationObserver(() => {
      if (!manual.isConnected) dispose();
    });
    activeManual = dispose;
    close.onclick = dismiss;
    manual.oncancel = event => {event.preventDefault(); dismiss();};
    manual.onclose = dismiss;
    window.addEventListener('keydown', onEscape, true);
    label.append(value);
    manual.append(label, close);
    (dialog ?? document.body).append(manual);
    if (typeof manual.showModal === 'function') manual.showModal();
    else manual.setAttribute('open','');
    observer.observe(document.body, { childList: true, subtree: true });
    value.focus();
    value.select();
    throw new Error('请手动复制');
  }
}

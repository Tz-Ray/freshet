export function byId<T extends Element>(id: string): T {
    const e = document.getElementById(id);
    if (!e) throw new Error(`no element #${id}`);
    return e as unknown as T;
}

type Child = Node | string | null | false;

/** Builds an element. Text always goes in as text, so names from the server cannot inject markup. */
export function h<K extends keyof HTMLElementTagNameMap>(
    tag: K,
    props: Partial<Omit<HTMLElementTagNameMap[K], 'style'>> & { class?: string } = {},
    ...children: Child[]
): HTMLElementTagNameMap[K] {
    const { class: name, ...rest } = props;
    const e = Object.assign(document.createElement(tag), rest);
    if (name) e.className = name;
    e.append(...children.filter((c): c is Node | string => c !== null && c !== false));
    return e;
}

export function svg(tag: string, attributes: Record<string, string | number>, text?: string): SVGElement {
    const e = document.createElementNS('http://www.w3.org/2000/svg', tag);
    for (const [k, v] of Object.entries(attributes)) e.setAttribute(k, String(v));
    if (text !== undefined) e.textContent = text;
    return e;
}

/** Sets text only when it differs, so that screen readers and selections are left alone. */
export function setText(e: Element, text: string): void {
    if (e.textContent !== text) e.textContent = text;
}

/** Puts a tooltip beside a point, inside its container. */
export function placeTip(tip: HTMLElement, x: number, y: number): void {
    tip.hidden = false;
    const box = tip.offsetParent!.getBoundingClientRect();
    const left = x + 14 + tip.offsetWidth > box.width ? x - 14 - tip.offsetWidth : x + 14;
    tip.style.left = `${Math.max(0, Math.min(box.width - tip.offsetWidth, left))}px`;
    tip.style.top = `${Math.max(0, Math.min(box.height - tip.offsetHeight, y - tip.offsetHeight / 2))}px`;
}

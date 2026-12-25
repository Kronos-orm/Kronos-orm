/* eslint-disable es-x/no-arrow-functions, es-x/no-class-fields, es-x/no-optional-catch-binding, lodash/prefer-lodash-method -- Angular 22 targets ES2022, native platform APIs. */
import {Component, DestroyRef, Input, inject, signal} from '@angular/core';
import TurndownService from 'turndown';
import {gfm} from 'turndown-plugin-gfm';
import {AppService} from '../../app.service';

@Component({
    selector: 'kronos-copy-markdown',
    standalone: true,
    template: `
        <button type="button" (click)="copy()" [attr.aria-label]="label()" [title]="label()">
            <svg width="16" height="16" viewBox="0 0 20 20" fill="none" stroke="currentColor"
                 stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                @switch (status()) {
                    @case ('copied') { <path stroke="var(--ng-doc-primary)" d="m3 11 4 4 10-10"/> }
                    @case ('failed') { <circle cx="10" cy="10" r="8"/><path d="M10 6v5m0 3v.2"/> }
                    @default { <rect x="7" y="7" width="10" height="11" rx="2"/><path d="M4 13H3V2h10v2"/> }
                }
            </svg>
            <span aria-live="polite">{{ label() }}</span>
        </button>`,
    styles: [`
        button {
            display: flex;
            align-items: center;
            justify-content: center;
            gap: 7px;
            min-width: 36px;
            height: 36px;
            cursor: pointer;
            color: var(--ng-doc-text);
            background: transparent;
            border: 0;
            border-radius: 5px;
            padding: 0 9px;
            font: 500 13px/1.2 var(--ng-doc-font-family);
            white-space: nowrap;
        }
        button:hover { background: var(--ng-doc-hover-background); color: var(--ng-doc-heading-color); }
        button:focus-visible { outline: 2px solid var(--ng-doc-primary); }
        @media (max-width: 1150px) {
            span { position: absolute; width: 1px; height: 1px; clip-path: inset(50%); overflow: hidden; }
        }
    `]
})
export class CopyMarkdownComponent {
    @Input({required: true}) public container!: HTMLElement;
    private readonly app = inject(AppService);
    protected readonly status = signal<'ready' | 'copied' | 'failed'>('ready');
    private reset?: ReturnType<typeof setTimeout>;
    private readonly destroy = inject(DestroyRef);

    public constructor() {
        this.destroy.onDestroy(() => { clearTimeout(this.reset); });
    }

    public label(): string {
        const zh = this.app.language === 'zh-CN';
        return this.status() === 'copied' ? (zh ? '已复制' : 'Copied') : this.status() === 'failed' ?
            (zh ? '复制失败' : 'Copy failed') : (zh ? '复制 Markdown' : 'Copy Markdown');
    }

    /** Copy the article as read, excluding interactive controls rendered by NgDoc. */
    public async copy(): Promise<void> {
        const article = this.container.querySelector('article');
        if (!article) return;
        try {
            const clone = article.cloneNode(true) as HTMLElement;
            clone.querySelectorAll('.ng-doc-page-controls, ng-doc-breadcrumb, ng-doc-page-navigation, ng-doc-toc, ' +
                'ng-doc-heading-anchor, ng-doc-copy-button, style, script').forEach(node => { node.remove(); });
            const converter = new TurndownService({headingStyle: 'atx', codeBlockStyle: 'fenced'});
            converter.use(gfm);
            await navigator.clipboard.writeText(converter.turndown(clone.innerHTML));
            this.status.set('copied');
        } catch {
            this.status.set('failed');
        }
        clearTimeout(this.reset);
        if (!this.destroy.destroyed) this.reset = setTimeout(() => { this.status.set('ready'); }, 2000);
    }
}

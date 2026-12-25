/* eslint-disable es-x/no-arrow-functions, es-x/no-class-fields, es-x/no-classes, es-x/no-optional-chaining, lodash/prefer-lodash-method -- Angular 22 targets ES2022, native platform APIs. */
import {DOCUMENT} from '@angular/common';
import {Component, ElementRef, inject, OnDestroy, signal, viewChild} from '@angular/core';
import {Router, Routes} from '@angular/router';
import {TranslocoPipe} from '@jsverse/transloco';
import {NG_DOC_ROUTING} from '@ng-doc/generated';
import {AppService} from '../app.service';

/** Only page slugs resolved from the generated, localized documentation may become an iframe URL. */
export function wikiPath(routes: Routes, language: string, slug: string): string | undefined {
    const chapter = routes.find(route => route.path?.startsWith(language + '/') &&
        route.children?.some(page => page.path === slug && !page.redirectTo));
    return slug && chapter ? `/documentation/${chapter.path}/${slug}` : undefined;
}

@Component({
    selector: 'document-wiki',
    standalone: true,
    imports: [TranslocoPipe],
    template: `
        <dialog #preview [class.maximized]="maximized" aria-label="Kronos Wiki"
                (click)="closeOnBackdrop($event)" (close)="releasePreview()">
            <div class="window">
                <header>
                    <button type="button" [title]="'JUMP_TO_WIKI' | transloco" (click)="expand()">
                        <svg viewBox="0 0 20 20" aria-hidden="true"><path d="M4 4h12v12M16 4 4 16"/></svg>
                        {{ 'JUMP_TO_WIKI' | transloco }}
                    </button>
                    <button type="button" class="resize" (click)="maximized = !maximized"
                            [attr.aria-label]="(maximized ? 'MAXIMIZED' : 'MAXIMIZE') | transloco"
                            [title]="(maximized ? 'MAXIMIZED' : 'MAXIMIZE') | transloco">
                        <svg viewBox="0 0 20 20" aria-hidden="true">
                            @if (maximized) {
                                <path d="M6 7V3h11v11h-4M3 7h10v10H3z"/>
                            } @else {
                                <rect x="3" y="3" width="14" height="14" rx="1"/>
                            }
                        </svg>
                    </button>
                    <a [href]="href" target="_blank" rel="noopener noreferrer"
                       [title]="'OPEN_IN_NEW_WINDOW' | transloco" [attr.aria-label]="'OPEN_IN_NEW_WINDOW' | transloco">
                        <svg viewBox="0 0 20 20" aria-hidden="true">
                            <path d="M10 4H3v13h13v-7M9 11l8-8m-5 0h5v5"/>
                        </svg>
                    </a>
                    <button type="button" autofocus [attr.aria-label]="'CLOSE_WIKI_DIALOG' | transloco"
                            [title]="'CLOSE_WIKI_DIALOG' | transloco" (click)="preview.close()">
                        <svg viewBox="0 0 20 20" aria-hidden="true"><path d="m4 4 12 12M16 4 4 16"/></svg>
                    </button>
                </header>
                <iframe #wikiFrame title="Kronos Wiki" src="about:blank" (load)="syncTheme(wikiFrame)"></iframe>
            </div>
        </dialog>
        @if (unavailable()) {
            <div class="notice" role="status">{{ 'COMING_SOON' | transloco }}</div>
        }
    `,
    styles: [`
        dialog, .notice {
            color: var(--kronos-doc-heading);
            background: var(--kronos-doc-background);
            border: 1px solid var(--kronos-doc-rule);
            border-radius: 8px;
        }
        dialog {
            margin: auto;
            padding: 0;
            overflow: hidden;
            width: 70vw;
            height: 70dvh;
            max-width: none;
            max-height: none;
        }
        dialog::backdrop { background: rgb(0 0 0 / 56%); }
        dialog.maximized { width: 100vw; height: 100dvh; border: none; border-radius: 0; }
        .window { display: flex; flex-direction: column; height: 100%; }
        header {
            display: flex;
            align-items: center;
            padding: 5px 10px;
            gap: 4px;
            border-bottom: 1px solid var(--kronos-doc-rule);
        }
        header :is(button, a) {
            display: inline-flex;
            justify-content: center;
            align-items: center;
            gap: 9px;
            padding: 0 11px;
            height: 38px;
            font-size: 14px;
            color: inherit;
            text-decoration: none;
            background: transparent;
            cursor: pointer;
            border: none;
            border-radius: 5px;
        }
        header > :first-child { margin-right: auto; }
        svg {
            width: 18px;
            height: 18px;
            fill: none;
            stroke: currentColor;
            stroke-width: 1.6;
            stroke-linecap: round;
            stroke-linejoin: round;
        }
        header :is(button, a):hover { background: var(--kronos-doc-highlight); color: var(--kronos-doc-primary); }
        iframe { flex: 1; min-height: 0; width: 100%; border: 0; }
        .notice {
            position: fixed;
            z-index: 1200;
            bottom: 24px;
            left: 50%;
            transform: translateX(-50%);
            padding: 10px 16px;
            font-size: 14px;
        }
        @media (max-width: 900px) {
            dialog { width: 100vw; height: 100dvh; border: none; border-radius: 0; }
            header .resize { display: none; }
        }
    `]
})
export class WikiComponent implements OnDestroy {
    private readonly document = inject(DOCUMENT);
    private readonly app = inject(AppService);
    private readonly wikiFrame = viewChild.required<ElementRef<HTMLIFrameElement>>('wikiFrame');
    private readonly router = inject(Router);
    private readonly preview = viewChild.required<ElementRef<HTMLDialogElement>>('preview');
    private noticeTimer?: ReturnType<typeof setTimeout>;
    private observer?: MutationObserver;
    private route = '';
    protected readonly unavailable = signal(false);
    protected maximized = false;
    protected href = '';

    /** The generated noun buttons send their page slug and optional heading through the documentation shell. */
    public open(request: {id: string; anchor?: string}): void {
        const path = wikiPath(NG_DOC_ROUTING, this.app.language, request.id);
        clearTimeout(this.noticeTimer);
        this.unavailable.set(!path);
        if (!path) {
            this.noticeTimer = setTimeout(() => this.unavailable.set(false), 3000);
            return;
        }
        this.route = this.router.serializeUrl(this.router.createUrlTree([path], {fragment: request.anchor}));
        // Lock the origin and path before adding the documentation route as a fragment.
        const url = new URL('/', this.document.location.origin);
        url.hash = this.route;
        this.href = url.href;
        this.wikiFrame().nativeElement.contentWindow?.location.replace(url.href);
        const dialog = this.preview().nativeElement;
        if (!dialog.open) dialog.showModal();
    }

    protected closeOnBackdrop(event: MouseEvent): void {
        const dialog = this.preview().nativeElement;
        if (event.target === dialog) dialog.close();
    }

    protected expand(): void {
        this.preview().nativeElement.close();
        void this.router.navigateByUrl(this.route);
    }

    /** Observe theme changes only while a same-origin preview is mounted. */
    protected syncTheme(frame: HTMLIFrameElement): void {
        this.observer?.disconnect();
        if (!frame.contentDocument || frame.contentDocument.URL === 'about:blank' || !this.preview().nativeElement.open) return;
        const root = this.document.documentElement;
        const apply = (): void => {
            const child = frame.contentDocument?.documentElement;
            if (!child) return;
            child.classList.toggle('dark', root.classList.contains('dark'));
            child.setAttribute('data-theme', root.getAttribute('data-theme') ?? 'auto');
        };
        apply();
        this.observer = new MutationObserver(apply);
        this.observer.observe(root, {attributes: true, attributeFilter: ['class', 'data-theme']});
    }

    protected releasePreview(): void {
        this.observer?.disconnect();
        this.observer = undefined;
        this.maximized = false;
        this.wikiFrame().nativeElement.contentWindow?.location.replace('about:blank');
    }

    public ngOnDestroy(): void {
        this.observer?.disconnect();
        clearTimeout(this.noticeTimer);
    }
}

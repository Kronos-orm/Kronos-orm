import {AfterViewInit, Directive, ElementRef, inject, OnDestroy, output} from '@angular/core';
import {Router} from '@angular/router';
import {documentationAnchorUrl, repositorySourceUrl} from './doc-links';

/** Compatibility boundary for controls rendered asynchronously by NgDoc. */
@Directive({selector: '[kronosDocLinks]', standalone: true})
export class NgDocLinksDirective implements AfterViewInit, OnDestroy {
    readonly wikiRequest = output<{id: string; anchor?: string}>();
    private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);
    private readonly router = inject(Router);
    private observer?: MutationObserver;
    private readonly listeners = new AbortController();

    ngAfterViewInit(): void {
        // A single delegated listener also handles headings inserted by later route renders.
        this.host.nativeElement.addEventListener('click', event => {
            if (!(event.target instanceof Element)) return;
            const term = event.target.closest<HTMLElement>('button[data-wiki-page]');
            if (term?.dataset['wikiPage']) {
                this.wikiRequest.emit({id: term.dataset['wikiPage'], anchor: term.dataset['wikiAnchor']});
                return;
            }
            const button = event.target.closest('ng-doc-heading-anchor button');
            // The stock button handles ordinary hash routes, but its URL helper drops route queries.
            if (!button || (button.closest('ng-doc-copy-button') && !this.router.url.includes('?'))) return;
            const anchor = button.closest('ng-doc-heading-anchor');
            const id = anchor?.closest('h1, h2, h3, h4, h5, h6')?.id || anchor?.getAttribute('anchor');
            if (!id) return;
            event.preventDefault(); event.stopImmediatePropagation();
            void navigator.clipboard.writeText(documentationAnchorUrl(window.location.origin, window.location.pathname,
                this.router.url.split('#', 1)[0] || '/', id));
        }, {capture: true, signal: this.listeners.signal});
        this.patchRepositorySourceLinks(this.host.nativeElement);
        // Search, TOC and code highlighting also update the DOM. Only inspect freshly inserted subtrees.
        this.observer = new MutationObserver(records => {
            for (const record of records) {
                record.addedNodes.forEach(node => {
                    if (node instanceof Element) this.patchRepositorySourceLinks(node);
                });
            }
        });
        this.observer.observe(this.host.nativeElement, {childList: true, subtree: true});
    }

    ngOnDestroy(): void { this.observer?.disconnect(); this.listeners.abort(); }

    private patchRepositorySourceLinks(root: Element): void {
        const selector = '.ng-doc-page-controls a[href], ng-doc-toc a[href]';
        if (root.matches(selector)) this.patchSource(root);
        root.querySelectorAll(selector).forEach(link => this.patchSource(link));
    }

    private patchSource(link: Element): void {
        const href = link.getAttribute('href');
        if (!href) return;
        const patched = repositorySourceUrl(href);
        if (patched !== href) link.setAttribute('href', patched);
    }
}

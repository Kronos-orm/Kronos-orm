import {afterRenderEffect, ChangeDetectionStrategy, Component, computed, ElementRef, inject, linkedSignal, signal, viewChild} from '@angular/core';
import {toSignal} from '@angular/core/rxjs-interop';
import {NavigationEnd, Router, RouterLink} from '@angular/router';
import {NgDocNavigation} from '@ng-doc/app';
import {NG_DOC_CONTEXT} from '@ng-doc/app/tokens';
import {filter, map} from 'rxjs';
import {LocaleService} from '../../locale/locale.service';

const byOrder = (a: NgDocNavigation, b: NgDocNavigation) => (a.order ?? 0) - (b.order ?? 0);
const documentPath = (url: string) => url.split(/[?#]/, 1)[0].replace(/\/$/, '');

/** Keep chapter numbering stable across filtering, and index slugs for API-name searches in either locale. */
export function chapterIndex(navigation: readonly NgDocNavigation[], language: string) {
    const prefix = '/documentation/' + language + '/';
    return navigation.filter(section => !section.hidden && section.route.startsWith(prefix)).sort(byOrder).map((section, index) => ({
        route: section.route,
        number: String(index + 1).padStart(2, '0'),
        title: section.title,
        pages: (section.children ?? []).filter(page => !page.hidden).sort(byOrder).map(page => ({
            route: page.route,
            title: page.title,
            search: [section.title, page.title, page.route.slice(prefix.length)].join(' ').toLowerCase(),
            // NgDoc tags with only a colour, e.g. ":stable", have no public badge text.
            badges: (page.metadata?.tags?.['status'] ?? []).map(tag => tag.replace(/^:\S+\s*/, '').trim()).filter(Boolean)
        }))
    }));
}

type Chapter = ReturnType<typeof chapterIndex>[number];

export function filterChapters(chapters: Chapter[], input: string): Chapter[] {
    const query = input.trim().toLowerCase();
    if (!query) return chapters;
    const terms = query.split(/\s+/);
    return chapters.map(chapter => ({
        ...chapter, pages: chapter.pages.filter(page => terms.every(term => page.search.includes(term)))
    })).filter(chapter => chapter.pages.length > 0);
}

@Component({
    selector: 'kronos-ng-doc-sidebar',
    standalone: true,
    changeDetection: ChangeDetectionStrategy.OnPush,
    imports: [RouterLink],
    templateUrl: './kronos-ng-doc-sidebar.component.html',
    styleUrl: './kronos-ng-doc-sidebar.component.css'
})
export class KronosNgDocSidebarComponent {
    private readonly navigation = inject(NG_DOC_CONTEXT).navigation;
    private readonly router = inject(Router);
    private readonly list = viewChild.required<ElementRef<HTMLElement>>('list');
    private readonly locale = inject(LocaleService).current;
    protected readonly chinese = computed(() => this.locale() === 'zh-CN');
    protected readonly query = signal('');
    protected readonly filtering = computed(() => !!this.query().trim());
    private readonly chapters = computed(() => chapterIndex(this.navigation, this.locale()));
    protected readonly results = computed(() => filterChapters(this.chapters(), this.query()));
    protected readonly path = toSignal(this.router.events.pipe(
        filter((event): event is NavigationEnd => event instanceof NavigationEnd),
        map(event => documentPath(event.urlAfterRedirects))
    ), {initialValue: documentPath(this.router.url)});
    private readonly activeChapter = computed(() =>
        this.chapters().find(chapter => chapter.pages.some(page => page.route === this.path()))?.route);
    // Remember manual expansion while ensuring that a new destination is immediately visible.
    private readonly open = linkedSignal<string, Set<string>>({
        source: this.path,
        computation: (_, previous) => {
            const valid = this.chapters().filter(chapter => previous?.value.has(chapter.route));
            const open = new Set(valid.map(chapter => chapter.route));
            const current = this.activeChapter();
            if (current) open.add(current);
            return open;
        }
    });
    private readonly currentVisible = computed(() => this.open().has(this.activeChapter() ?? ''));
    protected readonly expanded = computed(() => this.chapters().every(chapter => this.open().has(chapter.route)));

    constructor() {
        // Only scroll the chapter list. scrollIntoView() can also move the article off a deep-linked heading.
        afterRenderEffect(() => {
            this.path();
            const list = this.list().nativeElement;
            if (this.filtering()) {
                list.scrollTop = 0;
                return;
            }
            if (!this.currentVisible()) return;
            const link = list.querySelector('[aria-current="page"]');
            if (!link) return;
            const bounds = list.getBoundingClientRect();
            const row = link.getBoundingClientRect();
            if (row.top < bounds.top || row.bottom > bounds.bottom) {
                list.scrollTop += row.top - bounds.top - bounds.height / 3;
            }
        });
    }

    protected isOpen(route: string): boolean {
        return this.filtering() || this.open().has(route);
    }

    protected toggle(route: string): void {
        const open = new Set(this.open());
        if (open.has(route)) open.delete(route);
        else open.add(route);
        this.open.set(open);
    }

    protected toggleAll(): void {
        this.open.set(this.expanded() ? new Set<string>() : new Set(this.chapters().map(chapter => chapter.route)));
    }
}

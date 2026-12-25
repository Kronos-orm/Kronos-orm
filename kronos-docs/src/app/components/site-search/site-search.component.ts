import {NgTemplateOutlet} from '@angular/common';
import {Component, ElementRef, HostListener, Injector, OnDestroy, ViewChild, inject, signal} from '@angular/core';
import {Router} from '@angular/router';
import {Subscription} from 'rxjs';
import {AppService} from '../../app.service';
import {DocSearchEngine} from '../../doc-search-engine';

interface Destination {title: string; route: string; detail: string;}

@Component({
    standalone: true, imports: [NgTemplateOutlet],
    selector: 'kronos-site-search',
    templateUrl: './site-search.component.html',
    styleUrl: './site-search.component.css',
})
export class SiteSearchComponent implements OnDestroy {
    private readonly app = inject(AppService);
    private readonly injector = inject(Injector);
    private request?: Subscription;
    @ViewChild('sheet', {static: true}) sheet!: ElementRef<HTMLDialogElement>;
    @ViewChild('field', {static: true}) field!: ElementRef<HTMLInputElement>;
    readonly matches = signal<Destination[]>([]);
    readonly selected = signal(0);
    readonly pending = signal(false);
    readonly failed = signal(false);
    readonly query = signal('');
    get zh(): boolean { return this.app.language === 'zh-CN'; }

    @HostListener('document:keydown', ['$event'])
    shortcut(event: KeyboardEvent) {
        if (event.defaultPrevented || event.isComposing || event.altKey || this.sheet.nativeElement.open) return;
        const command = (event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'k';
        if (!command && (event.key !== '/' || event.ctrlKey || event.metaKey ||
            (event.target as HTMLElement)?.closest?.('input,textarea,select,[contenteditable]'))) return;
        event.preventDefault();
        this.open();
    }

    open() {
        const field = this.field.nativeElement;
        field.value = '';
        this.search('');
        this.sheet.nativeElement.showModal();
        field.focus();
    }

    search(value: string) {
        this.request?.unsubscribe();
        this.selected.set(0);
        this.failed.set(false);
        this.query.set(value.trim());
        this.pending.set(!!this.query());
        if (!this.query()) {
            const links = [
                ['安装', 'Installation', 'getting-started/installation'],
                ['第一个查询', 'First query', 'getting-started/first-query'],
                ['关联查询', 'Joins', 'query/join'],
                ['性能测试', 'Benchmarks', 'resources/benchmark'],
                ['事务', 'Transactions', 'database/transactions'],
                ['版本更新与迁移指南', 'Release notes & migration', 'resources/release-notes']
            ];
            this.matches.set(links.map(([cn, en, path]) => ({
                title: this.zh ? cn : en, route: '/documentation/' + this.app.language + '/' + path, detail: path
            })));
            return;
        }
        this.matches.set([]);
        this.request = this.injector.get(DocSearchEngine).search(this.query()).subscribe({
            next: results => {
                this.matches.set(results.map(({index}) => ({
                    title: index.title, route: index.route, detail: index.content ?? ''
                })));
                this.pending.set(false);
            },
            error: () => { this.pending.set(false); this.failed.set(true); }
        });
    }

    move(event: KeyboardEvent) {
        const size = this.matches().length;
        if (!size || event.isComposing) return;
        if (event.key === 'Enter') {
            event.preventDefault();
            this.visit(this.matches()[this.selected()]);
        } else if (event.key === 'ArrowUp' || event.key === 'ArrowDown') {
            event.preventDefault();
            this.selected.set((this.selected() + (event.key === 'ArrowUp' ? -1 : 1) + size) % size);
            this.sheet.nativeElement.querySelectorAll('[role=option]')[this.selected()]?.scrollIntoView({block: 'nearest'});
        }
    }

    visit(item: Destination) {
        this.sheet.nativeElement.close();
        void this.injector.get(Router).navigateByUrl(item.route);
    }

    cancel() { this.request?.unsubscribe(); }
    ngOnDestroy() { this.cancel(); }
}

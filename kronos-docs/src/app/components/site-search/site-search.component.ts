/* eslint-disable es-x/no-accessor-properties, es-x/no-array-prototype-map, es-x/no-arrow-functions, es-x/no-class-fields, es-x/no-classes, es-x/no-destructuring, es-x/no-keyword-properties, es-x/no-nullish-coalescing-operators, es-x/no-optional-chaining, es-x/no-string-prototype-trim, lodash/prefer-lodash-method, rxjs/macro -- Angular 22 targets ES2022, native platform APIs, no Babel macros. */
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
    styleUrl: './site-search.component.css'
})
export class SiteSearchComponent implements OnDestroy {
    private readonly app = inject(AppService);
    private readonly injector = inject(Injector);
    private request?: Subscription;
    @ViewChild('sheet', {static: true}) public sheet!: ElementRef<HTMLDialogElement>;
    @ViewChild('field', {static: true}) private field!: ElementRef<HTMLInputElement>;
    protected readonly matches = signal<Destination[]>([]);
    protected readonly selected = signal(0);
    protected readonly pending = signal(false);
    protected readonly failed = signal(false);
    protected readonly query = signal('');
    protected get zh(): boolean { return this.app.language === 'zh-CN'; }

    @HostListener('document:keydown', ['$event'])
    protected shortcut(event: KeyboardEvent): void {
        if (event.defaultPrevented || event.isComposing || event.altKey || this.sheet.nativeElement.open) return;
        if (!this.isSearchShortcut(event)) return;
        event.preventDefault();
        this.open();
    }

    private isSearchShortcut(event: KeyboardEvent): boolean {
        if (event.ctrlKey || event.metaKey) return event.key.toLowerCase() === 'k';
        const editing = event.target instanceof Element && event.target.closest('input,textarea,select,[contenteditable]');
        return event.key === '/' && !editing;
    }

    protected open(): void {
        const field = this.field.nativeElement;
        field.value = '';
        this.search('');
        this.sheet.nativeElement.showModal();
        field.focus();
    }

    public search(value: string): void {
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

    public move(event: KeyboardEvent): void {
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

    protected visit(item: Destination): void {
        this.sheet.nativeElement.close();
        void this.injector.get(Router).navigateByUrl(item.route);
    }

    protected cancel(): void { this.request?.unsubscribe(); }
    public ngOnDestroy(): void { this.cancel(); }
}

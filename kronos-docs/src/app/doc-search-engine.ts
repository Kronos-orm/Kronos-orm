/* eslint-disable es-x/no-arrow-functions, es-x/no-class-fields -- Angular 22 targets ES2022. */
import {inject, Injectable} from '@angular/core';
import {HttpClient} from '@angular/common/http';
import type {NgDocSearchEngine, NgDocSearchResult} from '@ng-doc/app';
import type {NgDocPageIndex} from '@ng-doc/core';
import {Observable, combineLatest, defer} from 'rxjs';
import {toObservable} from '@angular/core/rxjs-interop';
import {map, shareReplay} from 'rxjs/operators';
import {LocaleService} from './locale/locale.service';
import {createDocumentationSearch} from './search-policy';

@Injectable({providedIn: 'root'})
export class DocSearchEngine implements NgDocSearchEngine {
    private readonly locale = inject(LocaleService);
    private readonly http = inject(HttpClient);
    private readonly language$ = toObservable(this.locale.current);
    private readonly indexes$ = defer(() => this.http.get<NgDocPageIndex[]>('assets/ng-doc/indexes.json'))
        .pipe(shareReplay({bufferSize: 1, refCount: false}));
    private readonly rank$ = combineLatest([this.indexes$, this.language$]).pipe(
        map(([indexes, language]) => createDocumentationSearch(indexes, language)),
        shareReplay({bufferSize: 1, refCount: false})
    );

    public search(query: string): Observable<NgDocSearchResult[]> {
        return this.rank$.pipe(map(rank => rank(query)));
    }
}

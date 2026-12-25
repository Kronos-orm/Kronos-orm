/* eslint-disable es-x/no-spread-elements -- Angular 22 targets ES2022. */
import {provideDocumentationTexts} from './routes/documentation/documentation-texts';
import type {Routes} from '@angular/router';
import {
    NG_DOC_DEFAULT_PAGE_PROCESSORS, NG_DOC_DEFAULT_PAGE_SKELETON, NgDocSearchEngine,
    provideMainPageProcessor, provideMermaid, provideNgDocApp, providePageSkeleton
} from '@ng-doc/app';
import {NG_DOC_ROUTING, provideNgDocContext} from '@ng-doc/generated';
import {DocSearchEngine} from './doc-search-engine';
import {DocumentationComponent} from './routes/documentation/documentation.component';

/** Keep the generated bilingual page graph and renderers off the home and blog entry paths. */
export const documentationRoutes: Routes = [{
    path: '',
    component: DocumentationComponent,
    providers: [
        provideNgDocContext(),
        provideMermaid(),
        provideNgDocApp({contentAnchorScrolling: true, contentScrollPositionRestoration: 'enabled'}),
        ...provideDocumentationTexts(),
        {provide: NgDocSearchEngine, useExisting: DocSearchEngine},
        providePageSkeleton(NG_DOC_DEFAULT_PAGE_SKELETON),
        provideMainPageProcessor(NG_DOC_DEFAULT_PAGE_PROCESSORS)
    ],
    children: NG_DOC_ROUTING
}];

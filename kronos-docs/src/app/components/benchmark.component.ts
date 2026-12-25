import {Component, CUSTOM_ELEMENTS_SCHEMA, inject} from '@angular/core';
import {LocaleService} from '../locale/locale.service';
import '../../assets/benchmark/report.js';

@Component({
    selector: 'kronos-benchmark-markdown',
    standalone: true,
    schemas: [CUSTOM_ELEMENTS_SCHEMA],
    template: '<kronos-statistics [attr.lang]="locale.current()" />',
    styleUrl: './benchmark.component.css',
})
export class BenchmarkComponent {
    protected readonly locale = inject(LocaleService);
}

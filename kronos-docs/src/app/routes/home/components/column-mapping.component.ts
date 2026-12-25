import {ChangeDetectionStrategy, Component, input} from '@angular/core';
import {RevealIllustrationDirective} from './reveal-illustration.directive';

@Component({
    selector: 'kronos-column-mapping',
    changeDetection: ChangeDetectionStrategy.OnPush,
    imports: [RevealIllustrationDirective],
    templateUrl: './column-mapping.component.html',
    styleUrl: './column-mapping.component.css'
})
export class ColumnMappingComponent {
    readonly isZh = input.required<boolean>();
    readonly fields = ['userId', 'orderTotal', 'createdAt'];
    readonly routes = [
        'M0 28H65C125 28 115 64 162 64H238C285 64 275 28 335 28H400',
        'M0 84H400',
        'M0 140H65C125 140 115 104 162 104H238C285 104 275 140 335 140H400'
    ];
    selected = 0;

    /** Mirror Naming.LINE_HUMP's uppercase boundaries, including consecutive ASCII capitals. */
    columnName(value: string): string {
        return value.trim().replace(/(?!^)[A-Z]/g, '_$&').toLowerCase();
    }
}

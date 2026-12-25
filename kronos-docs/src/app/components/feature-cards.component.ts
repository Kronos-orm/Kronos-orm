/* eslint-disable es-x/no-class-fields -- Angular 22 targets ES2022. */
import {ChangeDetectionStrategy, Component} from '@angular/core';
import {TranslocoPipe} from '@jsverse/transloco';

@Component({
    selector: 'feature-cards',
    standalone: true,
    imports: [TranslocoPipe],
    changeDetection: ChangeDetectionStrategy.OnPush,
    template: `
        <ul>
            @for (key of features; track key) {
                <li>{{ key | transloco }}</li>
            }
        </ul>
    `,
    styles: `
        :host { display: block; }

        ul {
            display: grid;
            grid-template-columns: repeat(auto-fit, minmax(min(100%, 12rem), 1fr));
            gap: 12px 20px;
            margin: 1.5rem 0;
            padding: 16px 0;
            list-style: none;
            border-block: 1px solid var(--ng-doc-border-color);
        }

        li {
            display: flex;
            align-items: baseline;
            gap: 10px;
            margin: 0;
            padding: 0;
            color: var(--ng-doc-heading-color);
            font-size: .94rem;
            font-weight: 500;
            line-height: 1.5;
            text-wrap: pretty;
        }

        li::before {
            content: "";
            flex: 0 0 6px;
            height: 6px;
            background: var(--kronos-doc-primary, var(--ng-doc-primary));
        }
    `
})
export class FeatureCardsComponent {
    protected readonly features = ['FEATURE_1', 'FEATURE_2', 'FEATURE_3'] as const;
}

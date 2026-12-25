import {NgDocPage} from '@ng-doc/core';
import GettingStartedCategory from "../ng-doc.category";
import {FeatureCardsComponent} from "../../../../components/feature-cards.component";

const WelcomePage: NgDocPage = {
    title: `Introduce`,
    mdFile: './index.md',
    route: "introduce",
    category: GettingStartedCategory,
    order: 1,
    imports: [FeatureCardsComponent],
    demos: {FeatureCardsComponent}
};

export default WelcomePage;

/* 文件职责：换口、超时交接、整稿复用与扩廊统一比较保护、纵坡和涉水代价。 */
package net.shiroha233.roadweaver.planning.terrain;

record DraftScore(double deficit, boolean blocked, double crossingCost, boolean surveyedBank) {
    /** 普通走廊未做村口调查，只能比较纵坡。 */
    DraftScore(double deficit) { this(deficit, false, Double.NaN, false); }

    int compare(DraftScore other) {
        boolean comparable = !Double.isNaN(crossingCost) && !Double.isNaN(other.crossingCost);
        if (comparable && blocked != other.blocked) return Boolean.compare(blocked, other.blocked);
        int grade = Double.compare(deficit, other.deficit);
        if (grade != 0 || !comparable) return grade;
        int cost = Double.compare(crossingCost, other.crossingCost);
        return cost != 0 ? cost : Boolean.compare(other.surveyedBank, surveyedBank);
    }
}

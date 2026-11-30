# 通用骰式解析

复制同目录的 DiceExpression.java，并保留包名 chat.tabletop.dice。该类仅使用 Java 标准库，可用 JDK 17 或更新版本独立编译。调用示例：

```java
import chat.tabletop.dice.DiceExpression;

var roll = DiceExpression.roll("2d6kh1 + modifier", 3);
System.out.println(roll.total());
System.out.println(roll.rolls());
```

- 骰式支持 d6、2d20、kh 和 kl、括号、正负号以及整数四则运算。除法向零取整。每条骰式至少包含一颗骰子。
- modifier 读取传给 roll 的修正值。Result.total() 是计算结果，Result.rolls() 是按投掷顺序排列的逗号分隔结果，包含被舍弃的骰子。
- validate 检查语法和静态限制。投掷时还会检查除零和数值上限。无效骰式抛出 InvalidExpressionException。
- 可给 roll 传入一个 IntUnaryOperator，以便测试时固定每颗骰子的结果。函数接收骰子面数，返回 1 到面数之间的整数。

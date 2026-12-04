package fi.haagahelia.accounting.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fi.haagahelia.accounting.model.BudgetGroup;
import fi.haagahelia.accounting.model.Category;
import fi.haagahelia.accounting.model.DefaultCategoryTemplates;
import fi.haagahelia.accounting.repository.CategoryRepository;

@Service
public class GroupCategoryTemplateService {
    private final CategoryRepository categories;

    public GroupCategoryTemplateService(CategoryRepository categories) {
        this.categories = categories;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void createForNewGroup(BudgetGroup group) {
        categories.saveAll(DefaultCategoryTemplates.ALL.stream()
            .map(template -> Category.forGroup(
                template.name(), template.type(), group, template.key()
            ))
            .toList());
    }
}

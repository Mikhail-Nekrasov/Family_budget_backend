package fi.haagahelia.accounting.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fi.haagahelia.accounting.model.Category;
import fi.haagahelia.accounting.model.DefaultCategoryTemplates;
import fi.haagahelia.accounting.model.User;
import fi.haagahelia.accounting.repository.CategoryRepository;

@Service
public class RegistrationCategoryService {

    private final CategoryRepository categories;

    public RegistrationCategoryService(CategoryRepository categories) {
        this.categories = categories;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void createForNewUser(User user) {
        categories.saveAll(DefaultCategoryTemplates.ALL.stream()
            .map(template -> Category.fromTemplate(
                template.name(), template.type(), user, template.key()
            ))
            .toList());
    }
}
